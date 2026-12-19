package org.isabet.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import org.isabet.core.Started
import org.isabet.core.Wav

/**
 * Plays the alert sounds from shared/audio/<language>/ (packed as assets
 * <language>/<file>.wav from the repo's shared/ folder). One sound at a time, as
 * on PC (live.play_started): a start stops the sound playing, so an interrupting
 * alert cuts the one before it.
 */
class AlertPlayer(context: Context, alerts: Map<String, String>, language: String) {
    private val pool = SoundPool.Builder()
        .setMaxStreams(1)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()
    private val sounds = HashMap<String, Int>()
    private var stream = 0

    /** Sound length per alert id, for the alert manager's timing. */
    val durationsMs: Map<String, Long>

    init {
        val d = HashMap<String, Long>()
        for ((id, file) in alerts) {
            val path = "$language/$file"
            d[id] = context.assets.open(path).use { Wav.durationMs(it.readBytes()) }
            context.assets.openFd(path).use { sounds[id] = pool.load(it, 1) }
        }
        durationsMs = d
    }

    fun play(started: Started) {
        if (stream != 0) pool.stop(stream) // an interrupting start cuts the sound before it
        stream = sounds[started.id]?.let { pool.play(it, 1f, 1f, 1, 0, 1f) } ?: 0
    }

    fun stop() {
        if (stream != 0) pool.stop(stream)
        stream = 0
    }

    fun release() = pool.release()
}
