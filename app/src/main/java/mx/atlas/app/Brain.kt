package mx.atlas.app

import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.withTimeoutOrNull

/** Procesa una orden para Atlas, venga de la pantalla, del botón de asistente o de "Oye Atlas". */
object Brain {
    fun modelName(m: String) = when {
        m.contains("haiku") -> "Claude Haiku 5.5 · rápido"
        m.contains("opus") -> "Claude Opus 5.5 · profundo"
        m.contains("sonnet") -> "Claude Sonnet 5.5 · normal"
        else -> m
    }

    suspend fun handle(ctx: Context, text: String, activity: Activity? = null, after: String = "") {
        val t = text.trim()
        if (t.isEmpty()) return
        FollowUp.clear(ctx)
        AtlasState.add(Line(true, t))
        AtlasState.phase.value = Phase.THINKING
        try {
            val extra = if (after.isNotBlank()) "Lo último que tú (Atlas) le dijiste al señor mientras usabas el celular: \"$after\". Su respuesta de ahora contesta a eso." else ""
            val r = Api.chat(t, extra)
            AtlasState.add(Line(false, r.reply, note = r.model?.let { modelName(it) }))
            if (r.rulesChanged) runCatching { Rules.refresh() }
            when (r.ambient) {
                "on" -> if (activity is MainActivity) activity.startAmbient() else AmbientService.start(ctx)
                "off" -> AmbientService.stop(ctx)
            }
            Speaker.say(ctx, r.reply)
            if (r.geoChanged) runCatching { Geo.sync(ctx) }
            r.savePlace?.let { (nombre, tipo, radio) ->
                val res = Geo.savePlace(ctx, nombre, tipo, radio)
                if (res != "ok") { AtlasState.add(Line(false, res, note = "Lugares")); Speaker.say(ctx, res) }
                else if (!Geo.hasBackground(ctx)) {
                    val msg = "Lugar guardado. Para que le avise al llegar, en la app de Atlas permita la ubicación todo el tiempo."
                    AtlasState.add(Line(false, msg, note = "Lugares"))
                }
            }
            for (a in r.direct) {
                val res = DirectActions.run(ctx, a)
                runCatching { Api.actionResult("Resultado de ${a.optString("tipo")}: $res") }
                if (!res.startsWith("ok")) { AtlasState.add(Line(false, res, note = "Acción")); Speaker.say(ctx, res) }
                else AtlasState.add(Line(false, res.removePrefix("ok: ").replaceFirstChar { it.uppercase() }, note = "Hecho sin usar la pantalla"))
            }
            r.replyTo?.let { (contacto, texto) ->
                val res = Replies.send(ctx, contacto, texto)
                if (res != "ok") { AtlasState.add(Line(false, res, note = "WhatsApp")); Speaker.say(ctx, res) }
            }
            r.phoneGoal?.let { goal ->
                val svc = AtlasAccessibilityService.instance
                if (svc == null || !AtlasAccessibilityService.isEnabled(ctx)) {
                    val msg = "Para usar su pantalla necesito el permiso de accesibilidad. Actívelo en la app de Atlas."
                    AtlasState.add(Line(false, msg)); Speaker.say(ctx, msg)
                } else {
                    svc.runGoal(goal)
                    activity?.moveTaskToBack(true)
                }
            }
            // Fuera de la app: si Atlas preguntó algo, escuchar la respuesta sin que el señor tenga que abrirla.
            if (activity == null && r.phoneGoal == null && FollowUp.isQuestion(r.reply)) FollowUp.listen(ctx, r.reply)
            // Modo conversación: unos segundos para seguir hablando sin decir "Atlas".
            else if (r.phoneGoal == null) AmbientService.instance?.openConversation()
        } catch (e: Exception) {
            val msg = "Se me cruzaron los cables: ${e.message}"
            AtlasState.add(Line(false, msg, note = "Error"))
            if (activity == null) Speaker.say(ctx, "Se me cruzaron los cables, señor. Revise la app.")
        } finally {
            if (AtlasState.phase.value == Phase.THINKING) AtlasState.phase.value = Phase.IDLE
        }
    }
}

/**
 * Cuando Atlas pregunta algo y el señor no está en la app (trabajando en el celular, con la
 * pantalla en otra app), abre el micrófono para que conteste de viva voz. Si no se puede
 * escuchar, deja una notificación "Contestarle a Atlas" que abre el micrófono de un toque.
 */
object FollowUp {
    private const val NOTIF = 4343

    fun isQuestion(text: String) = text.contains('?') || text.contains('¿')

    /** Respuesta corta de sí/no a una confirmación; null si no quedó claro. */
    fun yesNo(text: String): Boolean? {
        val n = Rules.norm(text).trim().trimEnd('.', '!')
        if (Regex("^(no|nel|nop|nope|negativo|mejor no|todavia no|aun no|cancela|cancelalo|detente|para|alto)\\b").containsMatchIn(n)) return false
        if (Regex("^(si|sip|simon|claro|dale|va|sale|orale|hazlo|adelante|ok|okay|de acuerdo|afirmativo|por favor|mandalo|envialo|correcto|exacto|esta bien)\\b").containsMatchIn(n)) return true
        return null
    }

    /** Escucha una frase (hasta ~12 s). Devuelve null si no oyó o no hay micrófono. */
    suspend fun hear(ctx: Context): String? {
        val amb = AmbientService.instance
        amb?.hold(25_000)
        val l = Listener(ctx.applicationContext)
        if (!l.available) return null
        val prev = AtlasState.phase.value
        AtlasState.phase.value = Phase.LISTENING
        val bt = Headset.acquire(ctx)
        return try {
            if (bt) kotlinx.coroutines.delay(700)
            withTimeoutOrNull(12_000) { runCatching { l.listen { } }.getOrNull() }?.takeIf { it.isNotBlank() }
        } finally {
            if (bt) Headset.release(ctx)
            if (AtlasState.phase.value == Phase.LISTENING) AtlasState.phase.value = prev
        }
    }

    suspend fun listen(ctx: Context, question: String) {
        val heard = hear(ctx)
        if (heard != null) Brain.handle(ctx, heard, after = question)
        else notifyTap(ctx, question)
    }

    fun notifyTap(ctx: Context, question: String) {
        val open = PendingIntent.getActivity(
            ctx, 5,
            Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_ASSIST)
                .putExtra(MainActivity.EXTRA_AFTER, question)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        ctx.getSystemService(NotificationManager::class.java).notify(
            NOTIF,
            NotificationCompat.Builder(ctx, AtlasApp.CH_CONFIRM)
                .setSmallIcon(R.drawable.ic_stat_atlas)
                .setContentTitle("Atlas le preguntó algo")
                .setContentText(question)
                .setStyle(NotificationCompat.BigTextStyle().bigText(question))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .addAction(0, "Contestar", open)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun clear(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF) }
    }
}
