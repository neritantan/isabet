package org.isabet.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import android.util.Log
import org.isabet.core.Started
import org.isabet.core.Wav

/**
 * Plays the alert sounds from shared/audio/<language>/ (packed as assets
 * <language>/<file>.wav from the repo's shared/ folder). One sound at a time, as
 * on PC (live.play_started): a start stops the sound playing, so an interrupting
 * alert cuts the one before it.
 *
 * USAGE_MEDIA, so the ringer's silent and vibrate modes do not mute guidance (they
 * mute sonification); the media volume sets the level. All sounds are loaded in
 * the constructor; SoundPool loads asynchronously, so a start that comes before
 * its sound is ready is played as soon as it is, never dropped.
 *
 * [alerts]: alert id -> file, and the names of further clips that an alert can play
 * instead of its own (GuidanceActivity.clipFor).
 */
class AlertPlayer(context: Context, alerts: Map<String, String>, language: String) {
    private val pool = SoundPool.Builder()
        .setMaxStreams(1)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()
    private val sounds = HashMap<String, Int>()
    private val loaded = HashSet<Int>()
    private val lock = Any()
    private var stream = 0
    private var pending: String? = null
    private val t0 = SystemClock.elapsedRealtime()

    /** Sound length per alert id or clip name, for the alert manager's timing. */
    val durationsMs: Map<String, Long>

    init {
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            synchronized(lock) {
                if (status != 0) {
                    Log.e(TAG, "sound $sampleId failed to load ($status)")
                    return@setOnLoadCompleteListener
                }
                loaded.add(sampleId)
                if (loaded.size == sounds.size) {
                    Log.i(TAG, "all ${sounds.size} sounds loaded in ${SystemClock.elapsedRealtime() - t0} ms")
                }
                pending?.let { id ->
                    if (sounds[id] == sampleId) {
                        pending = null
                        startLocked(id, late = true)
                    }
                }
            }
        }
        val d = HashMap<String, Long>()
        synchronized(lock) {
            for ((id, file) in alerts) {
                val path = "$language/$file"
                d[id] = context.assets.open(path).use { Wav.durationMs(it.readBytes()) }
                context.assets.openFd(path).use { sounds[id] = pool.load(it, 1) }
            }
        }
        durationsMs = d
    }

    /** True once every sound is loaded. */
    val ready: Boolean get() = synchronized(lock) { loaded.size == sounds.size }

    /** [clip]: what the alert plays, by default its own sound. */
    fun play(started: Started, clip: String = started.id) = synchronized(lock) {
        if (stream != 0) pool.stop(stream) // an interrupting start cuts the sound before it
        stream = 0
        pending = null
        val sample = sounds[clip] ?: return@synchronized
        if (sample in loaded) startLocked(clip, late = false) else pending = clip
    }

    private fun startLocked(id: String, late: Boolean) {
        stream = pool.play(sounds.getValue(id), 1f, 1f, 1, 0, 1f)
        Log.i(TAG, "play $id stream=$stream${if (late) " (after load)" else ""} at ${SystemClock.elapsedRealtime() - t0} ms")
    }

    fun stop() = synchronized(lock) {
        if (stream != 0) pool.stop(stream)
        stream = 0
        pending = null
    }

    fun release() = pool.release()

    companion object {
        const val TAG = "IsabetAudio"
    }
}
