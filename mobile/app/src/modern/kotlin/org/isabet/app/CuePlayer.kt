package org.isabet.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.ui.TipMove
import java.io.FileNotFoundException

/**
 * The sounds that are not alerts and have no words: the ding (shared/audio/ding.wav) for a
 * drop the camera found, and the klink (shared/audio/klink.wav) as the glow begins. One
 * at a time, on a stream of its own, so a cue can never cut or delay an alert. The
 * caller stops it when an alert starts.
 */
class CuePlayer(context: Context) {
    private val pool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
    ).build()
    private val ding = load(context, "ding.wav")
    private val klink = load(context, "klink.wav")
    private var stream = 0

    private fun load(c: Context, path: String): Int = c.assets.openFd(path).use { pool.load(it, 1) }

    fun klink() = play(klink)

    fun ding() = play(ding)

    @Synchronized
    private fun play(sound: Int) {
        stop()
        stream = pool.play(sound, 1f, 1f, 1, 0, 1f)
    }

    @Synchronized
    fun stop() {
        if (stream != 0) pool.stop(stream)
        stream = 0
    }

    fun release() = pool.release()

    companion object {
        /**
         * The texts of a language's further clips, by name (shared/audio/<language>/clips.json);
         * empty for a language without them: its alerts then keep their one sound and text.
         */
        fun clips(context: Context, language: String): Map<String, String> = try {
            val json = context.assets.open("$language/clips.json").bufferedReader().use { it.readText() }
            Json.parseToJsonElement(json).jsonObject.mapValues { it.value.jsonPrimitive.content }
        } catch (_: FileNotFoundException) {
            emptyMap()
        }

        /** Those that say where the bottle has to go: name -> file. */
        fun moves(clips: Map<String, String>): Map<String, String> =
            TipMove.entries.map { it.clip }.filter { it in clips }.associateWith { "$it.wav" }
    }
}
