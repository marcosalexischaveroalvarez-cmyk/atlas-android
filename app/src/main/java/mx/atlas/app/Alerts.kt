package mx.atlas.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** Una regla de aviso: de qué apps y con qué palabras vale la pena interrumpir al señor. */
data class AlertRule(val id: String, val nombre: String, val apps: List<String>, val palabras: List<String>) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("nombre", nombre)
        .put("apps", JSONArray(apps)).put("palabras", JSONArray(palabras))

    companion object {
        fun from(j: JSONObject) = AlertRule(
            id = j.optString("id"),
            nombre = j.optString("nombre"),
            apps = j.optJSONArray("apps").strings(),
            palabras = j.optJSONArray("palabras").strings(),
        )

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }
    }
}

/** Reglas guardadas en Supabase con copia local, para revisar notificaciones sin internet ni costo. */
object Rules {
    fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    fun cached(): List<AlertRule> = runCatching {
        val arr = JSONArray(Prefs.rulesJson)
        (0 until arr.length()).map { AlertRule.from(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun save(list: List<AlertRule>) {
        Prefs.rulesJson = JSONArray(list.map { it.toJson() }).toString()
    }

    suspend fun refresh(): List<AlertRule> {
        val list = Api.rules()
        save(list)
        return list
    }

    suspend fun delete(rule: AlertRule): List<AlertRule> {
        Api.deleteRule(rule.id)
        val list = cached().filterNot { it.id == rule.id }
        save(list)
        return list
    }

    /** Devuelve la primera regla que cumple la notificación, o null. */
    fun match(pkg: String, appLabel: String, title: String, text: String): AlertRule? {
        val appHay = norm("$pkg $appLabel")
        val hay = norm("$title $text")
        return cached().firstOrNull { r ->
            val appOk = r.apps.isEmpty() || r.apps.any { appHay.contains(norm(it)) }
            val wordOk = r.palabras.isEmpty() || r.palabras.any { hay.contains(norm(it)) }
            appOk && wordOk
        }
    }

    fun listenerEnabled(ctx: Context): Boolean {
        val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(ctx, AtlasNotificationListener::class.java).flattenToString()
        return flat.split(':').any { it.equals(me, ignoreCase = true) }
    }

    fun openListenerSettings(ctx: Context) {
        ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * Lee las notificaciones que llegan y solo avisa (en voz y con una notificación propia) las que
 * cumplen una regla del señor. El texto de la notificación es información: jamás se ejecuta nada por él.
 */
class AtlasNotificationListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recent = LinkedHashMap<String, Long>()
    private var lastRefresh = 0L

    override fun onListenerConnected() {
        Speaker.init(applicationContext)
        refreshIfStale(force = true)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshIfStale(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRefresh < 30 * 60_000) return
        lastRefresh = now
        if (Prefs.token.isBlank()) return
        scope.launch { runCatching { Rules.refresh() } }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        refreshIfStale()

        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val label = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)

        Replies.capture(sbn.packageName, title, text, n)
        val rule = Rules.match(sbn.packageName, label, title, text) ?: return

        // WhatsApp y otras apps repiten la misma notificación al actualizarse: avisar una sola vez.
        val key = "${sbn.packageName}|$title|$text"
        val now = System.currentTimeMillis()
        recent.entries.removeAll { now - it.value > 120_000 }
        if (recent.containsKey(key)) return
        recent[key] = now

        val resumen = text.take(220)
        val dicho = "Señor, aviso de ${rule.nombre}. $title${if (resumen.isNotBlank()) ": $resumen" else ""}"
        AtlasState.add(Line(false, dicho, note = "Aviso · $label"))
        Replies.noteAlert(title, resumen, isChat = n.actions?.any { it.remoteInputs != null } == true)
        postAlert(rule.nombre, title, resumen)
        scope.launch { Speaker.say(applicationContext, dicho) }
    }

    private fun postAlert(nombre: String, title: String, text: String) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(this, AtlasApp.CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_atlas)
            .setContentTitle("Atlas · $nombre")
            .setContentText(listOf(title, text).filter { it.isNotBlank() }.joinToString(": "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(title, text).filter { it.isNotBlank() }.joinToString("\n")))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify((System.currentTimeMillis() % 100000).toInt() + 5000, notif)
    }
}
