package mx.atlas.app

import android.app.Activity
import android.content.Context

/** Procesa una orden para Atlas, venga de la pantalla, del botón de asistente o de "Oye Atlas". */
object Brain {
    fun modelName(m: String) = when {
        m.contains("haiku") -> "Claude Haiku 5.5 · rápido"
        m.contains("opus") -> "Claude Opus 5.5 · profundo"
        m.contains("sonnet") -> "Claude Sonnet 5.5 · normal"
        else -> m
    }

    suspend fun handle(ctx: Context, text: String, activity: Activity? = null) {
        val t = text.trim()
        if (t.isEmpty()) return
        AtlasState.add(Line(true, t))
        AtlasState.phase.value = Phase.THINKING
        try {
            val r = Api.chat(t)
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
        } catch (e: Exception) {
            val msg = "Se me cruzaron los cables: ${e.message}"
            AtlasState.add(Line(false, msg, note = "Error"))
            if (activity == null) Speaker.say(ctx, "Se me cruzaron los cables, señor. Revise la app.")
        } finally {
            if (AtlasState.phase.value == Phase.THINKING) AtlasState.phase.value = Phase.IDLE
        }
    }
}
