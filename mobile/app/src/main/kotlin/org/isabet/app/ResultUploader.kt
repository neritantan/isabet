package org.isabet.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import org.isabet.core.ResultSender
import org.isabet.core.ResultUpload
import org.isabet.core.SessionResult
import org.isabet.core.UploadStatus
import org.isabet.core.plan.PastList
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Sends session results to the cloud results API, on its own low-priority thread.
 * Only the result JSON (counts, times, flags) and a random device id go out, never
 * images or video. Every failure ends here, as a status or a log line: the screen,
 * the sounds and the session never notice. Off until a settings file with a key has
 * been pushed (docs/notes/android-cloud-client.md).
 *
 * One per process ([get]), so two activities never send the same kept result twice.
 */
class ResultUploader private constructor(private val app: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { work ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            work.run()
        }, "result-upload").apply { isDaemon = true }
    }

    // noBackupFilesDir: private to the app, and never in a backup or a phone-to-phone copy.
    private val sender by lazy { ResultSender(app.noBackupFilesDir.resolve("cloud"), log = { Log.i(TAG, it) }) }

    /**
     * A session runs (modern app): of the kept results no further one is sent until [start].
     * A request that is under way ends by itself, in a few seconds at most; cutting it could
     * leave the same result on the server twice.
     */
    @Volatile var quiet = false
        set(on) {
            field = on
            // not on the main thread: closing a TLS connection writes to the network
            if (on) Thread({ try { sender.stopListing() } catch (_: Exception) {} }, "result-list-stop").start()
        }

    /** At app start: takes a pushed settings file, makes the device id, tries the kept results once. */
    fun start() {
        quiet = false
        background {
            app.getExternalFilesDir(null)?.let { sender.importConfig(it.resolve(CONFIG_FILE)) }
            sender.deviceId()
            sender.retryQueued { quiet }
        }
    }

    /**
     * The device's results: first the list kept on the phone, then, if the server answers,
     * its own. [onList] runs on the main thread, always twice. During a session the server
     * is not asked.
     */
    fun pastDrops(onList: (PastList) -> Unit) = background {
        var l = PastList(emptyList(), fresh = false)
        try {
            l = l.copy(drops = sender.keptPastDrops())
            val kept = l
            main.post { onList(kept) }
            if (!quiet) l = sender.pastDrops()
        } finally {
            val last = l
            main.post { onList(last) }
        }
    }

    /** Returns at once; [onDone] gets the outcome on the main thread. */
    fun send(
        result: SessionResult,
        startedAt: Instant,
        rulesVersion: String,
        models: Map<String, String>,
        onDone: (UploadStatus) -> Unit = {},
    ) = background {
        val status = try {
            val appVersion = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
            sender.send { id -> ResultUpload.body(id, result, startedAt, appVersion, rulesVersion, models) }
        } catch (e: Exception) {
            Log.w(TAG, "send failed: ${e.javaClass.simpleName}")
            UploadStatus.REJECTED
        }
        Log.i(TAG, "result $status")
        main.post { onDone(status) }
    }

    private fun background(work: () -> Unit) {
        executor.execute {
            try {
                work()
            } catch (e: Exception) { // the class name only: a message could quote file contents
                Log.w(TAG, "failed: ${e.javaClass.simpleName}")
            }
        }
    }

    companion object {
        /** In the app's external files folder, where adb can put it. */
        const val CONFIG_FILE = "cloud.json"
        private const val TAG = "IsabetCloud"

        @Volatile private var instance: ResultUploader? = null

        fun get(context: Context): ResultUploader = instance ?: synchronized(this) {
            instance ?: ResultUploader(context.applicationContext).also { instance = it }
        }
    }
}
