package com.webbookarchiver.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.webbookarchiver.core.avatar.AvatarSpec
import com.webbookarchiver.core.avatar.Expression
import com.webbookarchiver.core.avatar.Expressions
import com.webbookarchiver.core.avatar.MouthShape
import com.webbookarchiver.core.avatar.MouthTrack
import com.webbookarchiver.core.avatar.SpeechText
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Voz del avatar con el TextToSpeech del sistema (sin conexión si la voz está
 * descargada). Android avisa del inicio de cada palabra (onRangeStart): con eso
 * la boca sigue a la voz letra a letra.
 */
class AvatarSpeaker(context: Context, private var spec: AvatarSpec) : TextToSpeech.OnInitListener {

    interface Listener {
        fun onSentence(text: String, expression: Expression) {}
        fun onIdle() {}
        fun onReady() {}
    }

    var listener: Listener? = null
    private val main = Handler(Looper.getMainLooper())
    private val tts = TextToSpeech(context.applicationContext, this)
    @Volatile private var ready = false
    private val pending = ArrayList<String>()
    private val texts = ConcurrentHashMap<String, String>()
    @Volatile private var track: MouthTrack? = null
    @Volatile private var queued = 0
    private var seq = 0

    val speaking: Boolean get() = queued > 0

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        applySpec(spec)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {
                val text = texts[id] ?: return
                // Mientras no lleguen las palabras, la boca sigue la frase entera.
                track = MouthTrack(text, SystemClock.uptimeMillis(), spec.rate)
                main.post { listener?.onSentence(text, Expressions.of(text)) }
            }

            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) {
                val text = texts[id] ?: return
                if (start in 0..end && end <= text.length) {
                    // La palabra y lo que la sigue hasta la siguiente (pausas incluidas).
                    var stop = end
                    while (stop < text.length && !text[stop].isLetterOrDigit()) stop++
                    track = MouthTrack(text.substring(start, stop), SystemClock.uptimeMillis(), spec.rate)
                }
            }

            override fun onDone(id: String) = finished(id)

            @Deprecated("API antigua")
            override fun onError(id: String) = finished(id)
            override fun onError(id: String, errorCode: Int) = finished(id)
            override fun onStop(id: String, interrupted: Boolean) = finished(id)
        })
        ready = true
        synchronized(pending) {
            pending.forEach { speakNow(it) }
            pending.clear()
        }
        main.post { listener?.onReady() }
    }

    private fun finished(id: String) {
        texts.remove(id)
        queued = (queued - 1).coerceAtLeast(0)
        if (queued == 0) {
            track = null
            main.post { listener?.onIdle() }
        }
    }

    fun applySpec(s: AvatarSpec) {
        spec = s
        runCatching {
            val v = s.voice?.let { name -> tts.voices?.firstOrNull { it.name == name } }
            if (v != null) tts.voice = v
            else tts.language = Locale("es", "ES").takeIf { tts.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE } ?: Locale.getDefault()
            tts.setSpeechRate(s.rate)
            tts.setPitch(s.pitch)
        }
    }

    /** Pone una frase en cola (se limpia el Markdown antes). */
    fun say(sentence: String) {
        val clean = SpeechText.clean(sentence)
        if (clean.isBlank()) return
        queued++
        if (!ready) synchronized(pending) { pending += clean } else speakNow(clean)
    }

    private fun speakNow(text: String) {
        val id = "avatar-${seq++}"
        texts[id] = text
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) finished(id)
    }

    fun stop() {
        synchronized(pending) { pending.clear() }
        texts.clear()
        queued = 0
        track = null
        runCatching { tts.stop() }
    }

    fun mouthAt(now: Long): MouthShape = track?.at(now) ?: MouthShape.REST

    fun shutdown() {
        stop()
        runCatching { tts.shutdown() }
    }

    /** Voces instaladas: primero las de español, después el resto por idioma. */
    fun voices(): List<Voice> = runCatching {
        (tts.voices ?: emptySet()).filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
            .sortedWith(compareBy<Voice>({ if (it.locale.language == "es") 0 else 1 }, { it.locale.toString() }, { it.name }))
    }.getOrDefault(emptyList())

    val isReady: Boolean get() = ready

    companion object {
        fun describe(v: Voice): String {
            val where = if (v.isNetworkConnectionRequired) "en línea" else "sin conexión"
            return "${v.locale.displayName} · ${v.name} ($where)"
        }
    }
}
