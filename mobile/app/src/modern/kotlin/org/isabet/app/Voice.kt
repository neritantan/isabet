package org.isabet.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import android.view.accessibility.AccessibilityManager
import org.isabet.core.ui.Spoken

/**
 * Says the sentences of the screens around the session (shared/audio/en), one at a time:
 * a new one ends the one before. Silent while TalkBack reads the screen itself. A sound
 * that cannot be played is only missing: the sentence is on the screen. Main thread only.
 */
class Voice(private val context: Context) {
    private val texts = CuePlayer.clips(context, LANGUAGE)
    private var player: MediaPlayer? = null

    /** The sentence as it is shown. */
    fun text(s: Spoken): String = texts[s.clip].orEmpty()

    fun say(s: Spoken) {
        stop()
        if (context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true) return
        val p = MediaPlayer()
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            context.assets.openFd("$LANGUAGE/${s.clip}.wav").use { p.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            p.setOnPreparedListener { if (it === player) it.start() }
            p.setOnCompletionListener { if (it === player) stop() }
            p.setOnErrorListener { _, _, _ -> true }
            player = p
            p.prepareAsync()
        } catch (e: Exception) {
            Log.w("IsabetVoice", "${s.clip}: ${e.javaClass.simpleName}")
            player = null
            p.release()
        }
    }

    fun stop() {
        player?.release()
        player = null
    }

    companion object {
        const val LANGUAGE = "en"
    }
}
