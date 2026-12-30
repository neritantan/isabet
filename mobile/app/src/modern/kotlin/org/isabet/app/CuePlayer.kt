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
 * The sounds that are not alerts: the ding (shared/audio/ding.wav) and "aligned", the
 * ding with "Hold still. Squeeze one drop." (shared/audio/<language>/aligned.wav; a
 * language without it has the ding alone). One at a time, on a stream of its own, so
 * a cue can never cut or delay an alert. The caller stops it when an alert starts.
 */
class CuePlayer(context: Context, language: String) {
    private val pool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
    ).build()
    private val ding = load(context, "ding.wav")
    private val aligned = load(context, "$language/aligned.wav") ?: ding
    private var stream = 0

    private fun load(c: Context, path: String): Int? = try {
        c.assets.openFd(path).use { pool.load(it, 1) }
    } catch (_: FileNotFoundException) {
        null
    }

    fun aligned() = play(aligned)

    fun ding() = play(ding)

    @Synchronized
    private fun play(sound: Int?) {
        stop()
        if (sound != null) stream = pool.play(sound, 1f, 1f, 1, 0, 1f)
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
