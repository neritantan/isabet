package org.isabet.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale

/**
 * "Read to me": the phone's own speech reads a screen out. Only with an English voice that is
 * on the phone, so nothing that is read leaves it (a medicine's name may be in it). The speech
 * engine is connected only while My eye care may need it, never during a session.
 * Main thread only; [changed]: [state] or [reading] is another.
 */
class ReadAloud(private val context: Context, private val changed: () -> Unit) {
    /** UNKNOWN: not asked yet. NONE: no engine or no such voice, and then no button. */
    enum class State { UNKNOWN, READY, NONE }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var connected = false
    private var waiting: List<String>? = null

    /** Counts connections and readings: an answer to an earlier one is not taken. */
    private var turn = 0

    var reading = false
        private set

    val state: State get() = known

    fun connect() {
        if (tts != null) return
        val mine = ++turn
        try {
            tts = TextToSpeech(context.applicationContext) { status -> main.post { if (mine == turn) connected(status) } } // it may answer before it returns
        } catch (e: Exception) {
            Log.w(TAG, "engine: ${e.javaClass.simpleName}")
            known = State.NONE
        }
    }

    private fun connected(status: Int) {
        val t = tts ?: return
        val voice = if (status == TextToSpeech.SUCCESS) try { choose(t) } catch (e: Exception) { null } else null
        if (voice == null || t.setVoice(voice) != TextToSpeech.SUCCESS) {
            known = State.NONE
            release()
        } else {
            known = State.READY
            connected = true
            waiting?.let(::speak)
        }
        changed()
    }

    /** The phone's own choice if it is an English one, else the best English one it has. */
    private fun choose(t: TextToSpeech): Voice? {
        val usable = t.voices.orEmpty().filter {
            it.locale.language in listOf("en", "eng") && !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
        }
        return usable.firstOrNull { it.name == t.defaultVoice?.name } ?: usable.sortedByDescending { it.quality }.let { l -> l.firstOrNull { it.locale.country in listOf(Locale.US.country, "USA") } ?: l.firstOrNull() }
    }

    fun read(texts: List<String>) {
        if (texts.isEmpty()) return
        reading = true
        if (connected) speak(texts) else {
            waiting = texts
            connect()
        }
        changed()
    }

    private fun speak(texts: List<String>) {
        val t = tts ?: return
        waiting = null
        val mine = ++turn
        val last = "$mine/${texts.lastIndex}"
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { if (id == last) ended() }
            @Deprecated("Deprecated in Java") override fun onError(id: String) = ended()
            override fun onError(id: String, code: Int) = ended()

            /** On the engine's thread. */
            private fun ended() { main.post { if (mine == turn && reading) { reading = false; changed() } } }
        })
        texts.forEachIndexed { i, s -> t.speak(s, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$mine/$i") }
    }

    fun stop() {
        waiting = null
        if (!reading) return
        reading = false
        if (connected) tts?.stop()
        changed()
    }

    /** Lets the engine go. */
    fun release() {
        stop()
        turn++
        connected = false
        tts?.shutdown()
        tts = null
    }

    private companion object {
        const val TAG = "IsabetRead"

        /** Kept while the app runs: the button is then there from the start, and the cards do not move under the finger. */
        var known = State.UNKNOWN
    }
}
