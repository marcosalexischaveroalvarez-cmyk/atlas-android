package mx.atlas.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modo escucha: con permiso explícito del señor, transcribe en el teléfono lo que oye el micrófono
 * y cada rato manda solo el texto a Atlas, que guarda en memoria lo importante. No se guarda audio.
 * Siempre muestra una notificación fija mientras escucha, y se apaga sola con batería baja o al pasar
 * las horas máximas.
 */
class AmbientService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var sr: SpeechRecognizer? = null
    private val buffer = StringBuilder()
    private var bufferStart = 0L
    private var startedAt = 0L
    private var lastFlush = 0L
    private var running = false
    private var held = false
    private var awaitingUntil = 0L
    // Reconocimiento: primero en el teléfono (sin internet); si el idioma no está descargado o falla, el de Google en línea.
    private var useOnDevice = true
    private var errorStreak = 0
    private var heardCount = 0
    private var waitingSince = 0L
    private var warned = false
    private var btHeld = false
    private var pausedFor: String? = null
    private var convoOpen = false
    private val convoEnd = Runnable {
        if (convoOpen) {
            convoOpen = false
            if (running && pausedFor == null) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Escuchando para recordar lo importante"))
        }
    }

    /**
     * Modo conversación: tras cada respuesta, la siguiente frase cuenta como orden aunque no diga "Atlas".
     * Se suma un margen porque el reconocedor entrega la frase unos segundos después de que el señor termina.
     */
    fun openConversation() {
        val secs = Prefs.convoSeconds
        if (secs <= 0 || !running || pausedFor != null) return
        val window = secs * 1000L + 3000L
        awaitingUntil = System.currentTimeMillis() + window
        convoOpen = true
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Te escucho… siga hablando sin decir \"Atlas\""))
        chime()
        main.removeCallbacks(convoEnd)
        main.postDelayed(convoEnd, window)
    }

    /** Sonido corto y bajito para saber que la ventana de conversación está abierta. */
    private fun chime() {
        runCatching {
            val tg = android.media.ToneGenerator(AudioManager.STREAM_NOTIFICATION, 30)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 120)
            main.postDelayed({ runCatching { tg.release() } }, 400)
        }
    }

    private fun inSchedule(): Boolean {
        if (!Prefs.ambientSchedule) return true
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return h in FROM_HOUR until TO_HOUR
    }

    /** Sin soltar el servicio: deja de oír un rato y vuelve sola (horario o batería baja). */
    private fun idle(reason: String, text: String, checkMs: Long) {
        if (pausedFor != reason) {
            pausedFor = reason
            flush()
            if (btHeld) { Headset.release(this); btHeld = false }
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
        }
        main.postDelayed({ listenLoop() }, checkMs)
    }
    private var muted = false
    private val unmute = Runnable { setMuted(false) }

    /**
     * El reconocedor de Android hace "bip" cada vez que empieza y termina. Se silencia el canal de
     * medios solo un instante alrededor de cada reinicio, y nunca si el señor está oyendo música.
     */
    private fun quiet(ms: Long) {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (AtlasState.phase.value == Phase.SPEAKING) return
        if (!muted && am.isMusicActive) return
        setMuted(true)
        main.removeCallbacks(unmute)
        main.postDelayed(unmute, ms)
    }

    /** Atlas va a hablar: devolver el volumen ya. */
    fun unmuteNow() { main.removeCallbacks(unmute); setMuted(false) }

    private fun setMuted(on: Boolean) {
        if (muted == on) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val dir = if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, dir, 0)
        }
        muted = on
    }

    /** Usa el micrófono de los audífonos si están conectados; lo suelta si se desconectan. */
    private fun syncHeadset() {
        val want = Prefs.headsetMic && Headset.connected(this)
        if (want && !btHeld) btHeld = Headset.acquire(this)
        else if (!want && btHeld) { Headset.release(this); btHeld = false }
    }

    companion object {
        const val ACTION_STOP = "mx.atlas.app.AMBIENT_STOP"
        private const val NOTIF_ID = 4242
        private const val FLUSH_MS = 5 * 60_000L
        private const val FLUSH_CHARS = 4000
        const val FROM_HOUR = 7   // 7 a. m.
        const val TO_HOUR = 24    // 12 de la noche
        val active = MutableStateFlow(false)
        var instance: AmbientService? = null
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, AmbientService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AmbientService::class.java).setAction(ACTION_STOP))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { shutdown("Listo, dejé de escuchar."); return START_NOT_STICKY }
        if (running) return START_STICKY
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification("Escuchando para recordar lo importante"), type)
        } catch (e: Exception) {
            AtlasState.add(Line(false, "No pude encender la escucha: ${e.message}", note = "Modo escucha"))
            stopSelf(); return START_NOT_STICKY
        }
        instance = this
        Speaker.init(applicationContext)
        running = true
        active.value = true
        Prefs.ambientOn = true
        startedAt = System.currentTimeMillis()
        lastFlush = startedAt
        listenLoop()
        return START_STICKY
    }

    /** Lo escuchado que todavía no se manda a la memoria (para que Atlas pueda contestar "¿qué escuchaste?"). */
    fun recent(): String = buffer.toString().takeLast(2500)

    /** El micrófono principal de la app lo necesita: soltarlo un momento. */
    fun hold(ms: Long = 20_000) {
        held = true
        runCatching { sr?.cancel() }
        main.postDelayed({ held = false; if (running) listenLoop() }, ms)
    }

    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AmbientService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, AtlasApp.CH_AGENT)
            .setSmallIcon(R.drawable.ic_stat_atlas)
            .setContentTitle("Atlas está escuchando")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Dejar de escuchar", stop)
            .build()
    }

    private fun listenLoop() {
        if (!running || held) return
        // Solo soltar el micrófono mientras Atlas habla o el micrófono principal escucha (máx. 90 s por si se atora el estado).
        val ph = AtlasState.phase.value
        if (ph == Phase.SPEAKING || ph == Phase.LISTENING) {
            if (waitingSince == 0L) waitingSince = System.currentTimeMillis()
            if (System.currentTimeMillis() - waitingSince < 90_000) { main.postDelayed({ listenLoop() }, 1500); return }
        }
        waitingSince = 0L
        if (shouldStopForBattery()) { idle("bateria", "En pausa: batería baja. Vuelvo a escuchar al cargar.", 5 * 60_000L); return }
        if (!inSchedule()) { idle("horario", "En pausa hasta las 7:00 a. m.", 60_000L); return }
        if (pausedFor != null) {
            pausedFor = null
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Escuchando para recordar lo importante"))
        }
        syncHeadset()
        if (System.currentTimeMillis() - lastFlush > FLUSH_MS || buffer.length > FLUSH_CHARS) flush()

        val onDevice = useOnDevice && Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        // En el teléfono (Android 13+) una sola sesión larga por segmentos: casi sin reinicios ni bips.
        val segmented = onDevice
        val r = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this) else SpeechRecognizer.createSpeechRecognizer(this)
        sr = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { quiet(700) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onSegmentResults(segmentResults: Bundle) { got(segmentResults) }
            override fun onEndOfSegmentedSession() { next(r, 150) }
            override fun onResults(results: Bundle?) {
                got(results)
                next(r, 150)
            }
            private fun got(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }
                errorStreak = 0
                // Mientras Atlas habla, no transcribirse a sí mismo.
                if (heard != null && AtlasState.phase.value != Phase.SPEAKING) {
                    heardCount++
                    if (!wakeWord(heard)) append(heard)
                    val hora = SimpleDateFormat("HH:mm", Locale("es", "MX")).format(Date())
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIF_ID, notification("Escuchando${if (btHeld) " por audífonos" else ""} · $heardCount frases (última $hora)${if (onDevice) "" else " · en línea"}"))
                }
            }
            override fun onError(error: Int) {
                // 6 = silencio, 7 = no entendió: normales. Lo demás cuenta como falla.
                if (error != 6 && error != 7) errorStreak++
                // 11/12/13 = el reconocedor del teléfono no tiene el español: pasar al de Google en línea.
                if (onDevice && (error == 11 || error == 12 || error == 13 || errorStreak >= 4)) {
                    useOnDevice = false; errorStreak = 0; next(r, 300); return
                }
                if (errorStreak >= 15 && !warned) {
                    warned = true
                    val msg = "No estoy pudiendo transcribir (error $error). Revise que tenga internet y la app Google actualizada."
                    AtlasState.add(Line(false, msg, note = "Modo escucha"))
                    getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(msg))
                }
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> shutdown("Necesito el permiso del micrófono para escuchar.")
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> next(r, 1500)
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> next(r, 5000)
                    else -> next(r, 250)
                }
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-MX")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            // Ojo: un mínimo largo hace que algunos reconocedores (Samsung) no entreguen nada hasta que pase.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15000L)
            if (segmented && Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
            }
        }
        quiet(2000)
        runCatching { r.startListening(i) }.onFailure { next(r, 3000) }
    }

    private fun next(r: SpeechRecognizer, delay: Long) {
        quiet(delay + 1500)
        runCatching { r.destroy() }
        if (sr === r) sr = null
        if (running) main.postDelayed({ listenLoop() }, delay)
    }

    /**
     * "Oye Atlas, …" o "Atlas, …" al inicio de una frase es una orden. Si solo dijo "Atlas",
     * la siguiente frase (en 12 s) es la orden.
     */
    private fun wakeWord(text: String): Boolean {
        val n = Rules.norm(text).trim()
        val awaiting = System.currentTimeMillis() < awaitingUntil
        val m = Regex("^(?:oye |hey |ey |oiga |ok |okay )?atlas\\b[ ,.:!?]*(.*)$").find(n)
        val command = when {
            m != null -> text.trim().takeLast(m.groupValues[1].length).trim()
            awaiting -> text.trim()
            else -> return false
        }
        if (m == null) {
            // Sin "Atlas": filtrar ruido (muy corto) y pláticas ajenas largas; se guardan como escuchado normal.
            if (command.length < 2 || command.length > 220) return false
            awaitingUntil = 0L
            convoOpen = false
            scope.launch { Brain.handle(this@AmbientService, command) }
            return true
        }
        awaitingUntil = 0L
        convoOpen = false
        if (command.length < 3) {
            awaitingUntil = System.currentTimeMillis() + 12_000
            scope.launch { Speaker.say(this@AmbientService, "¿Diga, señor?") }
            return true
        }
        scope.launch { Brain.handle(this@AmbientService, command) }
        return true
    }

    private fun append(text: String) {
        if (buffer.isEmpty()) bufferStart = System.currentTimeMillis()
        val hora = SimpleDateFormat("HH:mm", Locale("es", "MX")).format(Date())
        buffer.append('[').append(hora).append("] ").append(text.trim()).append('\n')
    }

    private fun flush() {
        lastFlush = System.currentTimeMillis()
        if (buffer.length < 40) { buffer.clear(); return }
        val fmt = SimpleDateFormat("d MMM HH:mm", Locale("es", "MX"))
        val text = buffer.toString()
        val from = fmt.format(Date(bufferStart))
        val to = fmt.format(Date())
        buffer.clear()
        scope.launch {
            runCatching { Api.ambient(text, from, to) }
                .onSuccess { (saved, rem) ->
                    if (saved + rem > 0) {
                        getSystemService(NotificationManager::class.java).notify(
                            NOTIF_ID, notification("Guardé $saved notas${if (rem > 0) " y $rem recordatorios" else ""} de lo último"),
                        )
                    }
                }
                .onFailure { AtlasState.add(Line(false, "No pude guardar lo escuchado: ${it.message}", note = "Modo escucha")) }
        }
    }

    private fun shouldStopForBattery(): Boolean {
        val st = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val level = st.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = st.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val plugged = st.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return !plugged && level >= 0 && level * 100 / scale < 15
    }

    private fun shutdown(msg: String) {
        main.removeCallbacks(unmute); setMuted(false)
        if (btHeld) { Headset.release(this); btHeld = false }
        if (running) flush()
        running = false
        active.value = false
        Prefs.ambientOn = false
        runCatching { sr?.destroy() }
        sr = null
        main.removeCallbacksAndMessages(null)
        AtlasState.add(Line(false, msg, note = "Modo escucha"))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        setMuted(false)
        active.value = false
        main.removeCallbacksAndMessages(null)
        runCatching { sr?.destroy() }
        // Dejar que el último envío termine antes de cancelar.
        main.postDelayed({ scope.cancel() }, 15_000)
        super.onDestroy()
    }
}
