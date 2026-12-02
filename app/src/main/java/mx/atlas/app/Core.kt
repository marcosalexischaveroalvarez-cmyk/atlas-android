package mx.atlas.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class AtlasApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_AGENT, "Atlas usando la pantalla", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_CONFIRM, "Confirmaciones de Atlas", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Avisos importantes de Atlas", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    companion object {
        const val CH_AGENT = "agent"
        const val CH_CONFIRM = "confirm"
        const val CH_ALERT = "alert"
    }
}

/** Ajustes guardados cifrados en el teléfono (el token nunca sale de aquí salvo hacia Supabase). */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = try {
            EncryptedSharedPreferences.create(
                "atlas_secure",
                MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                ctx,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            ctx.getSharedPreferences("atlas_plain", Context.MODE_PRIVATE)
        }
    }

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v.trim()).apply()
    var voice: String
        get() = sp.getString("voice", "") ?: ""
        set(v) = sp.edit().putString("voice", v).apply()
    var mode: String
        get() = sp.getString("mode", "auto") ?: "auto"
        set(v) = sp.edit().putString("mode", v).apply()
    var rulesJson: String
        get() = sp.getString("rules", "[]") ?: "[]"
        set(v) = sp.edit().putString("rules", v).apply()
    var ambientOn: Boolean
        get() = sp.getBoolean("ambient", false)
        set(v) = sp.edit().putBoolean("ambient", v).apply()
    /** Escucha solo de 7 a. m. a 12 de la noche (si no, siempre hasta que el señor la apague). */
    var ambientSchedule: Boolean
        get() = sp.getBoolean("ambient_schedule", false)
        set(v) = sp.edit().putBoolean("ambient_schedule", v).apply()
    /** Modo conversación: segundos que Atlas sigue oyendo tras responder, sin decir "Atlas" (0 = apagado). */
    var convoSeconds: Int
        get() = sp.getInt("convo_seconds", 8)
        set(v) = sp.edit().putInt("convo_seconds", v).apply()
    var curtain: Boolean
        get() = sp.getBoolean("curtain", true)
        set(v) = sp.edit().putBoolean("curtain", v).apply()
    /** Escuchar por el micrófono de los audífonos Bluetooth cuando estén conectados. */
    var headsetMic: Boolean
        get() = sp.getBoolean("headset_mic", true)
        set(v) = sp.edit().putBoolean("headset_mic", v).apply()
    var muted: Boolean
        get() = sp.getBoolean("muted", false)
        set(v) = sp.edit().putBoolean("muted", v).apply()
}

class AtlasError(message: String, val code: Int = 0) : IOException(message)

data class ChatReply(val reply: String, val phoneGoal: String?, val model: String?, val rulesChanged: Boolean = false, val ambient: String? = null, val replyTo: Pair<String, String>? = null, val savePlace: Triple<String, String, Int>? = null, val geoChanged: Boolean = false, val direct: List<JSONObject> = emptyList())
data class PhoneAction(
    val tipo: String,
    val id: Int?,
    val texto: String?,
    val direccion: String?,
    val app: String?,
    val decir: String,
    val exito: Boolean?,
)
data class Voice(val name: String, val tier: String)

/** Cliente de las funciones de Atlas en Supabase. */
object Api {
    private fun post(fn: String, body: JSONObject, timeoutMs: Int = 60_000): Pair<Int, ByteArray> {
        val token = Prefs.token
        if (token.isBlank()) throw AtlasError("Falta el token de Atlas en Ajustes", 401)
        val conn = URL("${BuildConfig.SUPABASE_FUNCTIONS}/$fn").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-atlas-token", token)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(String(bytes)).optString("error") }.getOrNull()
                throw AtlasError(
                    when (code) {
                        401 -> "El token no coincide con ATLAS_APP_TOKEN de Supabase"
                        503 -> msg ?: "Falta configurar un secreto en Supabase"
                        else -> msg?.ifBlank { null } ?: "Error $code"
                    }, code
                )
            }
            return code to bytes
        } finally {
            conn.disconnect()
        }
    }

    suspend fun chat(message: String, extra: String = ""): ChatReply = withContext(Dispatchers.IO) {
        val context = listOf(extra, Replies.context()).filter { it.isNotBlank() }.joinToString("\n")
        val amb = AmbientService.instance
        val body = JSONObject().put("message", message).put("mode", Prefs.mode).put("context", context)
            .put("ambient_on", amb != null)
        amb?.recent()?.takeIf { it.isNotBlank() }?.let { body.put("heard", it) }
        val (_, b) = post("atlas-chat", body)
        val j = JSONObject(String(b))
        j.optJSONObject("spend")?.let { AtlasState.spend.value = it.optDouble("today", 0.0) to it.optDouble("month", 0.0) }
        ChatReply(
            reply = j.optString("reply", "Listo, señor."),
            phoneGoal = j.optString("phone_goal").takeIf { it.isNotBlank() && it != "null" },
            model = j.optString("model").ifBlank { null },
            rulesChanged = j.optBoolean("rules_changed", false),
            ambient = j.optString("ambient").takeIf { it == "on" || it == "off" },
            savePlace = j.optJSONObject("save_place")?.let { Triple(it.optString("nombre"), it.optString("tipo", "otro"), it.optInt("radio", 150)) }?.takeIf { it.first.isNotBlank() },
            geoChanged = j.optBoolean("geo_changed", false),
            direct = j.optJSONArray("direct_actions")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }.orEmpty(),
            replyTo = j.optJSONObject("reply_to")?.let { it.optString("contacto") to it.optString("texto") }?.takeIf { it.second.isNotBlank() },
        )
    }

    /** Última versión publicada de la app (sin pasar por GitHub): (versionCode, notas, enlace de descarga). */
    suspend fun checkUpdate(): Triple<Int, String, String?> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-update", JSONObject().put("op", "check"), 20_000)
        val j = JSONObject(String(b))
        Triple(j.optInt("version_code", 0), j.optString("notes"), j.optString("url").ifBlank { null })
    }

    /** Manda lo escuchado para que Atlas guarde lo importante. Devuelve (notas, recordatorios). */
    suspend fun ambient(text: String, from: String, to: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-sync", JSONObject().put("op", "ambient").put("text", text).put("from", from).put("to", to), 90_000)
        val j = JSONObject(String(b))
        j.optInt("saved") to j.optInt("reminders")
    }

    /** Próximos recordatorios por hora: (id, cuándo ISO, texto). */
    suspend fun upcomingReminders(): List<Triple<String, String, String>> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-sync", JSONObject().put("op", "reminders"), 20_000)
        val arr = JSONObject(String(b)).optJSONArray("reminders") ?: JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { Triple(it.optString("id"), it.optString("remind_at"), it.optString("text")) }
            .filter { it.first.isNotBlank() && it.second.isNotBlank() }
    }

    /** Si ya toca (después de las 9 pm) y no existe, arma el resumen del día. */
    suspend fun dailyIfDue(): String? = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-sync", JSONObject().put("op", "daily"), 90_000)
        val j = JSONObject(String(b))
        if (j.optBoolean("ready")) j.optString("summary").ifBlank { null } else null
    }

    suspend fun savePlace(name: String, kind: String, lat: Double, lng: Double, radius: Int) = withContext(Dispatchers.IO) {
        post("atlas-sync", JSONObject().put("op", "place_save").put("name", name).put("kind", kind).put("lat", lat).put("lng", lng).put("radius", radius), 20_000)
        Unit
    }

    suspend fun geoPlaces(): List<GeoPlace> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-sync", JSONObject().put("op", "geo"), 20_000)
        val arr = JSONObject(String(b)).optJSONArray("places") ?: JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            GeoPlace(it.optString("id"), it.optString("name"), it.optDouble("latitude"), it.optDouble("longitude"), it.optInt("radius_m", 150))
        }.filter { it.id.isNotBlank() && !it.lat.isNaN() && !it.lng.isNaN() }
    }

    suspend fun geoEnter(placeId: String): Pair<String, List<String>> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-sync", JSONObject().put("op", "geo_enter").put("place_id", placeId), 20_000)
        val j = JSONObject(String(b))
        val arr = j.optJSONArray("reminders") ?: JSONArray()
        j.optString("place") to (0 until arr.length()).map { arr.getJSONObject(it).optString("text") }.filter { it.isNotBlank() }
    }

    suspend fun markReminder(id: String, status: String) = withContext(Dispatchers.IO) {
        post("atlas-sync", JSONObject().put("op", "reminder_mark").put("id", id).put("status", status), 20_000)
        Unit
    }

    suspend fun rules(): List<AlertRule> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-chat", JSONObject().put("op", "rules"), 20_000)
        val arr = JSONObject(String(b)).optJSONArray("rules") ?: JSONArray()
        (0 until arr.length()).map { AlertRule.from(arr.getJSONObject(it)) }
    }

    suspend fun deleteRule(id: String) = withContext(Dispatchers.IO) {
        post("atlas-chat", JSONObject().put("op", "rule_delete").put("id", id), 20_000)
        Unit
    }

    suspend fun phone(goal: String, screen: String, app: String, steps: JSONArray, escalate: Boolean, apps: List<String>?): Pair<PhoneAction, String?> =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("goal", goal).put("screen", screen).put("app", app)
                .put("steps", steps).put("escalate", escalate)
            if (apps != null) body.put("apps", JSONArray(apps))
            val (_, b) = post("atlas-phone", body, 90_000)
            val j = JSONObject(String(b))
            val a = j.getJSONObject("action")
            PhoneAction(
                tipo = a.optString("tipo", "terminar"),
                id = if (a.has("id")) a.optInt("id") else null,
                texto = a.optString("texto").ifBlank { null },
                direccion = a.optString("direccion").ifBlank { null },
                app = a.optString("app").ifBlank { null },
                decir = a.optString("decir", ""),
                exito = if (a.has("exito")) a.optBoolean("exito") else null,
            ) to j.optString("model").ifBlank { null }
        }

    /** Deja en la conversación lo que pasó con una acción, para que Atlas lo recuerde. */
    suspend fun actionResult(line: String) = withContext(Dispatchers.IO) {
        post("atlas-chat", JSONObject().put("op", "action_result").put("line", line.take(300)))
    }

    suspend fun usage() = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-chat", JSONObject().put("op", "usage"))
        val j = JSONObject(String(b))
        AtlasState.spend.value = j.optDouble("today", 0.0) to j.optDouble("month", 0.0)
    }

    suspend fun speech(text: String, voice: String): ByteArray = withContext(Dispatchers.IO) {
        val body = JSONObject().put("text", text)
        if (voice.isNotBlank()) body.put("voice", voice)
        post("atlas-voz", body).second
    }

    suspend fun voices(): List<Voice> = withContext(Dispatchers.IO) {
        val (_, b) = post("atlas-voz", JSONObject().put("op", "voices"))
        val arr = JSONObject(String(b)).optJSONArray("voices") ?: JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it).let { v -> Voice(v.getString("name"), v.optString("tier")) } }
    }
}

enum class Phase { IDLE, LISTENING, THINKING, SPEAKING, ACTING }

data class Line(val fromMe: Boolean, val text: String, val note: String? = null)

/** Estado compartido entre la pantalla principal y el servicio de accesibilidad. */
object AtlasState {
    val phase = MutableStateFlow(Phase.IDLE)
    private val _lines = MutableStateFlow(listOf<Line>())
    val lines = _lines.asStateFlow()
    val agentStatus = MutableStateFlow<String?>(null)
    /** Gasto estimado en la API de Anthropic (USD): hoy y este mes, hora de Mérida. */
    val spend = MutableStateFlow<Pair<Double, Double>?>(null)

    fun add(line: Line) {
        _lines.value = (_lines.value + line).takeLast(60)
    }
}
