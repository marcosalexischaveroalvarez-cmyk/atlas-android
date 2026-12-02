package mx.atlas.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * La voz de Atlas: Google Cloud TTS (vía la función atlas-voz) y, si falla o no hay
 * llave todavía, la voz del propio Android como respaldo.
 */
object Speaker {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private val lock = Mutex()
    var lastError: String? = null
        private set

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val t = tts!!
                t.language = Locale("es", "MX")
                // Preferir una voz masculina local si existe.
                t.voices?.filter { it.locale.language == "es" }
                    ?.firstOrNull { it.name.contains("male", true) && !it.name.contains("female", true) }
                    ?.let { t.voice = it }
                t.setPitch(0.85f)
            }
        }
    }

    fun stop() {
        runCatching { player?.stop(); player?.release() }
        player = null
        tts?.stop()
    }

    /** Habla y regresa cuando termina. */
    suspend fun say(ctx: Context, text: String) {
        if (text.isBlank() || Prefs.muted) return
        lock.withLock {
            AtlasState.phase.value = Phase.SPEAKING
            // La voz debe oírse: quitar el silencio de los bips y cerrar el canal de llamada de los audífonos.
            AmbientService.instance?.unmuteNow()
            Headset.pause(ctx)
            try {
                val ok = runCatching { playCloud(ctx, text) }.onFailure { lastError = it.message }.isSuccess
                if (!ok) playLocal(ctx, text)
            } finally {
                if (AtlasState.phase.value == Phase.SPEAKING) AtlasState.phase.value = Phase.IDLE
                Headset.resume(ctx)
            }
        }
    }

    private suspend fun playCloud(ctx: Context, text: String) {
        val bytes = Api.speech(text.take(1500), Prefs.voice)
        val f = withContext(Dispatchers.IO) {
            File(ctx.cacheDir, "atlas_voz.mp3").apply { writeBytes(bytes) }
        }
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val mp = MediaPlayer()
                player = mp
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                mp.setDataSource(f.absolutePath)
                mp.setOnCompletionListener { it.release(); player = null; if (cont.isActive) cont.resume(Unit) }
                mp.setOnErrorListener { p, _, _ -> p.release(); player = null; if (cont.isActive) cont.resume(Unit); true }
                mp.setOnPreparedListener { it.start() }
                mp.prepareAsync()
                cont.invokeOnCancellation { runCatching { mp.stop(); mp.release() } }
            }
        }
    }

    private suspend fun playLocal(ctx: Context, text: String) {
        if (tts == null) init(ctx)
        // La voz de Android tarda en arrancar la primera vez: esperar hasta 3 s en vez de quedarse callado.
        var waited = 0
        while (!ttsReady && waited < 3000) { delay(100); waited += 100 }
        val t = tts ?: return
        if (!ttsReady) { lastError = "La voz de Android no está lista"; return }
        t.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        val done = CompletableDeferred<Unit>()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.complete(Unit) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { done.complete(Unit) }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "atlas")
        done.await()
    }
}

/** Escucha una frase en español y la devuelve como texto (o null si no oyó nada). */
class Listener(private val ctx: Context) {
    private var sr: SpeechRecognizer? = null

    val available get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    suspend fun listen(onPartial: (String) -> Unit): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val r = SpeechRecognizer.createSpeechRecognizer(ctx)
            sr = r
            fun finish(v: String?) {
                runCatching { r.destroy() }
                sr = null
                if (cont.isActive) cont.resume(v)
            }
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) = finish(null)
                override fun onResults(results: Bundle?) =
                    finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
                override fun onPartialResults(partial: Bundle?) {
                    partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-MX")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            r.startListening(i)
            cont.invokeOnCancellation { runCatching { r.destroy() } }
        }
    }

    fun stop() { sr?.stopListening() }
}
