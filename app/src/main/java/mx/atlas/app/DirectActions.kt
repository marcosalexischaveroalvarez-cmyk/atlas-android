package mx.atlas.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.TimeZone

/**
 * Acciones que Atlas hace directo con Android, sin tomar la pantalla: alarmas, temporizadores,
 * eventos del calendario, llamadas y navegación. La pantalla queda solo como último recurso.
 */
object DirectActions {
    val PERMISSIONS = arrayOf(
        Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR,
        Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE,
    )

    private fun has(ctx: Context, p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    /** El servicio de accesibilidad puede abrir cosas aunque Atlas esté en segundo plano. */
    private fun launch(ctx: Context, i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (AtlasAccessibilityService.instance ?: ctx).startActivity(i)
    }

    /** Ejecuta la acción y devuelve "ok: …" o un mensaje de por qué no se pudo. */
    fun run(ctx: Context, a: JSONObject): String = try {
        when (a.optString("tipo")) {
            "alarma" -> alarm(ctx, a)
            "temporizador" -> timer(ctx, a)
            "evento" -> event(ctx, a)
            "llamar" -> call(ctx, a)
            "navegar" -> navigate(ctx, a)
            else -> "No conozco esa acción."
        }
    } catch (e: Exception) {
        "No pude hacerlo: ${e.message}"
    }

    private fun alarm(ctx: Context, a: JSONObject): String {
        val (h, m) = a.optString("hora").split(":").let { (it.getOrNull(0)?.trim()?.toIntOrNull() ?: -1) to (it.getOrNull(1)?.trim()?.toIntOrNull() ?: 0) }
        if (h !in 0..23 || m !in 0..59) return "La hora de la alarma no es válida."
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        a.optString("mensaje").takeIf { it.isNotBlank() }?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it.take(60)) }
        val map = mapOf("dom" to Calendar.SUNDAY, "lun" to Calendar.MONDAY, "mar" to Calendar.TUESDAY, "mie" to Calendar.WEDNESDAY,
            "jue" to Calendar.THURSDAY, "vie" to Calendar.FRIDAY, "sab" to Calendar.SATURDAY)
        val days = a.optJSONArray("dias")?.let { arr -> (0 until arr.length()).mapNotNull { map[Rules.norm(arr.optString(it)).take(3)] } }.orEmpty()
        if (days.isNotEmpty()) i.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.distinct()))
        launch(ctx, i)
        return "ok: alarma a las %02d:%02d%s".format(h, m, if (days.isNotEmpty()) " (repetida)" else "")
    }

    private fun timer(ctx: Context, a: JSONObject): String {
        val s = a.optInt("segundos", 0)
        if (s !in 1..86_400) return "La duración del temporizador no es válida."
        val i = Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        a.optString("mensaje").takeIf { it.isNotBlank() }?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it.take(60)) }
        launch(ctx, i)
        return "ok: temporizador de ${s / 60} min ${s % 60} s"
    }

    private fun event(ctx: Context, a: JSONObject): String {
        val title = a.optString("titulo").trim().take(120).ifBlank { return "Falta el título del evento." }
        val start = runCatching { OffsetDateTime.parse(a.optString("inicio")).toInstant().toEpochMilli() }.getOrNull()
            ?: return "La fecha del evento no es válida."
        val end = runCatching { OffsetDateTime.parse(a.optString("fin")).toInstant().toEpochMilli() }.getOrNull() ?: (start + 3_600_000)
        val place = a.optString("lugar").take(160)
        if (!has(ctx, Manifest.permission.WRITE_CALENDAR) || !has(ctx, Manifest.permission.READ_CALENDAR)) {
            return "Necesito permiso del calendario. Ábrame y acepte el permiso de Calendario."
        }
        val cr = ctx.contentResolver
        val calId = cr.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            "${CalendarContract.Calendars.VISIBLE}=1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null, null,
        )?.use { c ->
            var first: Long? = null
            var primary: Long? = null
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (first == null) first = id
                if (c.getInt(1) == 1 && primary == null) primary = id
            }
            primary ?: first
        } ?: return "No encontré un calendario en el teléfono donde guardar."
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            if (place.isNotBlank()) put(CalendarContract.Events.EVENT_LOCATION, place)
        }
        val uri = cr.insert(CalendarContract.Events.CONTENT_URI, v) ?: return "El calendario no aceptó el evento."
        val eventId = uri.lastPathSegment?.toLongOrNull()
        if (eventId != null) runCatching {
            cr.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, a.optInt("aviso_min", 15))
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
        }
        return "ok: evento \"$title\" en el calendario"
    }

    private fun call(ctx: Context, a: JSONObject): String {
        val who = a.optString("contacto").trim()
        val digits = who.filter { it.isDigit() || it == '+' }
        val number = if (digits.count { it.isDigit() } >= 7) digits else findNumber(ctx, who)
            ?: return if (!has(ctx, Manifest.permission.READ_CONTACTS)) "Necesito permiso de Contactos para buscar a $who."
            else "No encontré a \"$who\" en sus contactos."
        if (!has(ctx, Manifest.permission.CALL_PHONE)) {
            launch(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))))
            return "Abrí el marcador con el número; falta el permiso de llamadas para marcar solo."
        }
        launch(ctx, Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number))))
        return "ok: llamando a ${who.ifBlank { number }}"
    }

    private fun findNumber(ctx: Context, name: String): String? {
        if (name.isBlank() || !has(ctx, Manifest.permission.READ_CONTACTS)) return null
        val want = Rules.norm(name)
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null,
        )?.use { c ->
            var partial: String? = null
            while (c.moveToNext()) {
                val n = Rules.norm(c.getString(0) ?: continue)
                val num = c.getString(1) ?: continue
                if (n == want) return num
                if (partial == null && (n.contains(want) || want.contains(n))) partial = num
            }
            return partial
        }
        return null
    }

    private fun navigate(ctx: Context, a: JSONObject): String {
        val dest = a.optString("destino").trim().ifBlank { return "Falta el destino." }
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest)))
        if (i.resolveActivity(ctx.packageManager) == null) i.data = Uri.parse("geo:0,0?q=" + Uri.encode(dest))
        launch(ctx, i)
        return "ok: navegación a $dest"
    }
}
