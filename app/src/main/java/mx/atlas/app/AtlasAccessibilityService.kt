package mx.atlas.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.coroutines.resume

/**
 * El "manos" de Atlas: lee la pantalla como texto (árbol de accesibilidad), le pregunta a
 * Claude (función atlas-phone) cuál es la siguiente acción y la ejecuta. Siempre pide
 * confirmación antes de enviar, pagar o borrar.
 */
class AtlasAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var nodes: List<AccessibilityNodeInfo> = emptyList()
    private var pendingConfirm: CompletableDeferred<Boolean>? = null
    private var curtain: TextView? = null

    /** Cortina oscura encima de la pantalla mientras Atlas trabaja; no recibe toques, así que todo pasa por debajo. */
    private fun showCurtain(text: String) {
        if (!Prefs.curtain) return
        val wm = getSystemService(WindowManager::class.java) ?: return
        val v = curtain ?: TextView(this).apply {
            setBackgroundColor(Color.argb(242, 4, 24, 28))
            setTextColor(Color.rgb(228, 243, 241))
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { tv ->
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            )
            runCatching { wm.addView(tv, lp); curtain = tv }.onFailure { return }
        }
        v.text = "Atlas trabajando…\n\n$text\n\nPara detenerlo baje las notificaciones y toque Detener."
    }

    private fun hideCurtain() {
        curtain?.let { v -> runCatching { getSystemService(WindowManager::class.java)?.removeView(v) } }
        curtain = null
    }

    override fun onServiceConnected() {
        instance = this
        Speaker.init(this)
        // La escucha queda encendida hasta que el señor la apague: si el sistema la cerró, reanudarla.
        if (Prefs.ambientOn && !AmbientService.active.value) runCatching { AmbientService.start(this) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        stopGoal("Me quitaron el permiso de pantalla, señor.")
        instance = null
        super.onDestroy()
    }

    // ---------- control ----------

    fun runGoal(goal: String) {
        job?.cancel()
        job = scope.launch { loop(goal) }
    }

    fun stopGoal(reason: String? = null) {
        job?.cancel()
        job = null
        pendingConfirm?.complete(false)
        cancelNotifs()
        hideCurtain()
        AtlasState.agentStatus.value = null
        if (AtlasState.phase.value == Phase.ACTING) AtlasState.phase.value = Phase.IDLE
        if (reason != null) AtlasState.add(Line(false, reason))
    }

    fun answerConfirm(yes: Boolean) {
        pendingConfirm?.complete(yes)
    }

    private fun locked() = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    private suspend fun loop(goal: String) {
        // Android no deja tocar nada detrás del bloqueo: pedir que desbloquee y esperar hasta 1 minuto.
        if (locked()) {
            say("Señor, desbloquee el teléfono y lo hago.")
            var waited = 0
            while (locked() && waited < 60_000) { delay(1000); waited += 1000 }
            if (locked()) {
                say("Sigue bloqueado; lo dejo pendiente. Pídamelo otra vez cuando lo desbloquee.")
                runCatching { Api.actionResult("Resultado en el celular (NO LOGRADO, 0 pasos) para \"${goal.removePrefix("[dificil]").trim().take(120)}\": el teléfono estaba bloqueado") }
                return
            }
        }
        AtlasState.phase.value = Phase.ACTING
        val shown = goal.removePrefix("[dificil]").trim()
        AtlasState.agentStatus.value = shown
        showWorking(shown)
        showCurtain(shown)
        val steps = JSONArray()
        var lastScreen = ""
        var sameCount = 0
        val apps = launchableApps().keys.toList()
        try {
            for (i in 0 until MAX_STEPS) {
                delay(if (i == 0) 900 else 700)
                val (screen, app) = dumpScreen()
                sameCount = if (screen == lastScreen) sameCount + 1 else 0
                lastScreen = screen
                val (action, _) = try {
                    Api.phone(goal, screen, app, steps, escalate = sameCount >= 2 || i >= 15, apps = if (i == 0) apps else null)
                } catch (e: Exception) {
                    say("No pude pensar el siguiente paso: ${e.message}")
                    break
                }
                val step = JSONObject().put("accion", action.tipo).put("app", app)
                action.id?.let { step.put("id", it) }
                action.texto?.let { step.put("texto", it.take(120)) }
                AtlasState.agentStatus.value = action.decir.ifBlank { action.tipo }
                if (action.tipo != "confirmar" && action.tipo != "terminar") showCurtain(action.decir.ifBlank { shown })

                when (action.tipo) {
                    "terminar" -> {
                        hideCurtain()
                        val dicho = action.decir.ifBlank { if (action.exito == true) "Listo, señor." else "No pude, señor." }
                        say(dicho)
                        if (FollowUp.isQuestion(dicho)) {
                            cancelNotifs()
                            AtlasState.agentStatus.value = null
                            AtlasState.phase.value = Phase.IDLE
                            val ctx = applicationContext
                            scope.launch { FollowUp.listen(ctx, dicho) }
                        }
                        return
                    }
                    "confirmar" -> {
                        val q = action.decir.ifBlank { "¿Lo hago, señor?" }
                        hideCurtain()
                        val yes = askConfirm(q)
                        steps.put(step.put("resultado", if (yes) "Marcos autorizó: $q" else "Marcos NO autorizó"))
                        if (!yes) { say("Va, no hago nada. Ahí lo dejo."); return }
                        continue
                    }
                    else -> {
                        val result = execute(action)
                        steps.put(step.put("resultado", result))
                    }
                }
            }
            if (job?.isActive == true) say("Me tardé demasiados pasos, señor. Mejor lo dejo aquí para no hacer un desastre.")
        } finally {
            hideCurtain()
            cancelNotifs()
            AtlasState.agentStatus.value = null
            if (AtlasState.phase.value == Phase.ACTING) AtlasState.phase.value = Phase.IDLE
        }
    }

    private suspend fun say(text: String) {
        AtlasState.add(Line(false, text))
        Speaker.say(this, text)
        AtlasState.phase.value = Phase.ACTING
    }

    // ---------- pantalla → texto ----------

    private fun dumpScreen(): Pair<String, String> {
        val root = rootInActiveWindow ?: return "(no se puede leer la pantalla)" to "desconocida"
        val pkg = root.packageName?.toString() ?: "desconocida"
        val list = mutableListOf<AccessibilityNodeInfo>()
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || list.size >= MAX_NODES || depth > 40) return
            if (!n.isVisibleToUser) return
            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (android.os.Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim().orEmpty() else ""
            val interesting = text.isNotEmpty() || desc.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            if (interesting) {
                list += n
                val idx = list.size
                val kind = n.className?.toString()?.substringAfterLast('.') ?: "Vista"
                val flags = buildList {
                    if (n.isClickable) add("clic")
                    if (n.isEditable) add("editable")
                    if (n.isScrollable) add("desliza")
                    if (n.isCheckable) add(if (n.isChecked) "marcado" else "sin marcar")
                    if (n.isSelected) add("seleccionado")
                    if (!n.isEnabled) add("desactivado")
                }.joinToString(",")
                val label = listOf(text, desc.takeIf { it != text }, hint.takeIf { it.isNotEmpty() && text.isEmpty() }?.let { "pista: $it" })
                    .filterNotNull().filter { it.isNotEmpty() }.joinToString(" | ").replace('\n', ' ').take(160)
                sb.append("[").append(idx).append("] ").append(kind)
                if (label.isNotEmpty()) sb.append(" \"").append(label).append('"')
                if (flags.isNotEmpty()) sb.append(" (").append(flags).append(')')
                sb.append('\n')
            }
            for (c in 0 until n.childCount) walk(n.getChild(c), depth + 1)
        }
        walk(root, 0)
        nodes = list
        return sb.toString().ifBlank { "(pantalla sin elementos legibles)" } to pkg
    }

    // ---------- acciones ----------

    private suspend fun execute(a: PhoneAction): String {
        return when (a.tipo) {
            "tocar" -> node(a.id)?.let { clickable(it)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)?.takeIf { ok -> ok }?.let { "ok" } ?: tapAt(it) } ?: "id no existe"
            "mantener" -> node(a.id)?.let { n ->
                if (clickable(n)?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true) "ok" else tapAt(n, 800)
            } ?: "id no existe"
            "escribir" -> node(a.id)?.let { n ->
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, a.texto ?: "")
                }
                if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "ok" else "no se pudo escribir"
            } ?: "id no existe"
            "deslizar" -> swipe(a.direccion ?: "abajo")
            "atras" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "ok" else "falló"
            "inicio" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) "ok" else "falló"
            "abrir_app" -> openApp(a.app ?: "")
            "esperar" -> { delay(1500); "esperé" }
            else -> "acción desconocida"
        }
    }

    private fun node(id: Int?): AccessibilityNodeInfo? = id?.let { nodes.getOrNull(it - 1) }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable) return cur
            cur = cur.parent; hops++
        }
        return null
    }

    private suspend fun tapAt(n: AccessibilityNodeInfo, durationMs: Long = 60): String {
        val r = Rect(); n.getBoundsInScreen(r)
        if (r.isEmpty) return "sin posición"
        val p = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        return if (gesture(p, durationMs)) "ok (toque por posición)" else "falló el toque"
    }

    private suspend fun swipe(dir: String): String {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        val p = Path()
        when (dir) {
            "abajo" -> { p.moveTo(w / 2, h * 0.75f); p.lineTo(w / 2, h * 0.3f) }   // ver más abajo
            "arriba" -> { p.moveTo(w / 2, h * 0.3f); p.lineTo(w / 2, h * 0.75f) }
            "izquierda" -> { p.moveTo(w * 0.85f, h / 2); p.lineTo(w * 0.15f, h / 2) }
            else -> { p.moveTo(w * 0.15f, h / 2); p.lineTo(w * 0.85f, h / 2) }
        }
        return if (gesture(p, 350)) "ok" else "falló"
    }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").trim()

    private fun launchableApps(): Map<String, String> {
        val pm = packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0).associate { it.loadLabel(pm).toString() to it.activityInfo.packageName }
    }

    private fun openApp(name: String): String {
        val apps = launchableApps()
        val target = norm(name)
        val pkg = apps.entries.firstOrNull { norm(it.key) == target }?.value
            ?: apps.entries.firstOrNull { norm(it.key).contains(target) || target.contains(norm(it.key)) }?.value
            ?: return "no encontré la app \"$name\""
        val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return "no se puede abrir"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return "abrí $pkg"
    }

    // ---------- notificaciones (trabajando / confirmar / detener) ----------

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this, code,
            Intent(this, AgentActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun showWorking(goal: String) {
        val n = NotificationCompat.Builder(this, AtlasApp.CH_AGENT)
            .setSmallIcon(R.drawable.ic_stat_atlas)
            .setContentTitle("Atlas está usando la pantalla")
            .setContentText(goal)
            .setOngoing(true)
            .addAction(0, "Detener", pi(ACTION_STOP, 1))
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_WORKING, n)
    }

    private suspend fun askConfirm(question: String): Boolean {
        val d = CompletableDeferred<Boolean>()
        pendingConfirm = d
        val n = NotificationCompat.Builder(this, AtlasApp.CH_CONFIRM)
            .setSmallIcon(R.drawable.ic_stat_atlas)
            .setContentTitle("Atlas necesita su permiso")
            .setContentText(question)
            .setStyle(NotificationCompat.BigTextStyle().bigText(question))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, "Sí, hazlo", pi(ACTION_YES, 2))
            .addAction(0, "No", pi(ACTION_NO, 3))
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_CONFIRM, n)
        AtlasState.add(Line(false, question, note = "Esperando su permiso"))
        Speaker.say(this, question)
        // También se puede contestar de viva voz ("sí", "dale", "no"), sin tocar la notificación.
        val voice = scope.launch {
            repeat(2) {
                if (d.isCompleted) return@launch
                val heard = FollowUp.hear(this@AtlasAccessibilityService) ?: return@repeat
                when (FollowUp.yesNo(heard)) {
                    true -> { AtlasState.add(Line(true, heard)); d.complete(true); return@launch }
                    false -> { AtlasState.add(Line(true, heard)); d.complete(false); return@launch }
                    null -> if (it == 0) Speaker.say(this@AtlasAccessibilityService, "¿Sí o no, señor?")
                }
            }
        }
        val answer = withTimeoutOrNull(90_000) { d.await() } ?: false
        voice.cancel()
        getSystemService(NotificationManager::class.java).cancel(NOTIF_CONFIRM)
        pendingConfirm = null
        return answer
    }

    private fun cancelNotifs() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_WORKING); nm.cancel(NOTIF_CONFIRM)
    }

    companion object {
        @Volatile var instance: AtlasAccessibilityService? = null
        const val MAX_STEPS = 25
        const val MAX_NODES = 220
        const val NOTIF_WORKING = 41
        const val NOTIF_CONFIRM = 42
        const val ACTION_STOP = "mx.atlas.app.STOP"
        const val ACTION_YES = "mx.atlas.app.YES"
        const val ACTION_NO = "mx.atlas.app.NO"

        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = ComponentName(ctx, AtlasAccessibilityService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}

class AgentActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val s = AtlasAccessibilityService.instance ?: return
        when (intent.action) {
            AtlasAccessibilityService.ACTION_STOP -> s.stopGoal("Detenido, señor. Suelto la pantalla.")
            AtlasAccessibilityService.ACTION_YES -> s.answerConfirm(true)
            AtlasAccessibilityService.ACTION_NO -> s.answerConfirm(false)
        }
    }
}
