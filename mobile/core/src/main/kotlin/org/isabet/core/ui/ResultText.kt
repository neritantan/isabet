package org.isabet.core.ui

import org.isabet.core.UploadStatus
import kotlin.math.floor

/** What of a session's result is shown, as keys: the words come from the screen's language files. */
object ResultText {
    /** Seconds rounded half up; null when unknown or not a number. */
    fun seconds(s: Double?): Long? = s?.takeIf { it.isFinite() && it >= 0 }?.let { floor(it + 0.5).toLong() }

    enum class Cloud { SAVED, QUEUED, REJECTED }

    /** The cloud line: only once the answer has come, none without a key. */
    fun cloud(status: UploadStatus?): Cloud? = when (status) {
        UploadStatus.SAVED -> Cloud.SAVED
        UploadStatus.QUEUED -> Cloud.QUEUED
        UploadStatus.REJECTED -> Cloud.REJECTED
        UploadStatus.DISABLED, null -> null
    }
}
