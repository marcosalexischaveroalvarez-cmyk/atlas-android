package mx.atlas.app

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * Guarda en memoria (solo mientras la app vive) las notificaciones de chats que traen botón de
 * "Responder", para que Atlas conteste sin abrir la app. Nada de esto se sube al servidor salvo
 * el resumen corto de los últimos avisos que el señor ya escuchó.
 */
object Replies {
    private data class Entry(val title: String, val pkg: String, val text: String, val action: Notification.Action, val at: Long)

    private val byChat = LinkedHashMap<String, Entry>()
    private var lastChat: String? = null
    private val recentAlerts = ArrayDeque<Pair<Long, String>>()

    private val messagingPkgs = listOf("com.whatsapp", "com.whatsapp.w4b", "org.telegram", "com.facebook.orca", "com.google.android.apps.messaging")

    fun capture(pkg: String, title: String, text: String, n: Notification) {
        if (messagingPkgs.none { pkg.startsWith(it) }) return
        val action = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true } ?: return
        val key = Rules.norm(title)
        synchronized(this) {
            byChat.remove(key)
            byChat[key] = Entry(title, pkg, text, action, System.currentTimeMillis())
            while (byChat.size > 40) byChat.remove(byChat.keys.first())
        }
    }

    fun noteAlert(title: String, text: String, isChat: Boolean) {
        synchronized(this) {
            if (isChat) lastChat = Rules.norm(title)
            recentAlerts.addLast(System.currentTimeMillis() to "$title: ${text.take(200)}")
            while (recentAlerts.size > 5) recentAlerts.removeFirst()
        }
    }

    /** Últimos avisos de los 15 minutos recientes, para que Atlas sepa a qué se refiere "contéstale". */
    fun context(): String = synchronized(this) {
        val since = System.currentTimeMillis() - 15 * 60_000
        recentAlerts.filter { it.first > since }.joinToString("\n") { "- " + it.second }
    }

    /** Envía [texto] al chat que más se parezca a [contacto] (o al último que avisó). */
    fun send(ctx: Context, contacto: String, texto: String): String {
        val entry = synchronized(this) {
            val want = Rules.norm(contacto)
            when {
                want.isNotBlank() -> byChat.values.lastOrNull { Rules.norm(it.title) == want }
                    ?: byChat.values.lastOrNull { Rules.norm(it.title).contains(want) || want.contains(Rules.norm(it.title)) }
                else -> lastChat?.let { byChat[it] } ?: byChat.values.lastOrNull()
            }
        } ?: return "No tengo una notificación reciente de ${contacto.ifBlank { "ese chat" }}. Puedo abrir WhatsApp y mandarlo desde la pantalla si quiere."
        return try {
            val inputs = entry.action.remoteInputs ?: return "Ese chat no deja contestar desde la notificación."
            val intent = Intent()
            val results = Bundle()
            inputs.forEach { results.putCharSequence(it.resultKey, texto) }
            RemoteInput.addResultsToIntent(inputs, intent, results)
            entry.action.actionIntent.send(ctx, 0, intent)
            AtlasState.add(Line(false, "Enviado a ${entry.title}: $texto", note = "WhatsApp"))
            "ok"
        } catch (e: Exception) {
            "No pude mandarlo desde la notificación (${e.message}). La notificación pudo haberse cerrado."
        }
    }
}
