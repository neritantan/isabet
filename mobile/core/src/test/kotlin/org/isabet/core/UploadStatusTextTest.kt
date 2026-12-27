package org.isabet.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UploadStatusTextTest {
    @Test
    fun `without a key or while sending the screen shows nothing new`() {
        assertNull(UploadStatusText.tr(UploadStatus.DISABLED))
        assertNull(UploadStatusText.tr(null))
    }

    @Test
    fun `every other status has its own plain line`() {
        val lines = listOf(UploadStatus.SAVED, UploadStatus.QUEUED, UploadStatus.REJECTED).map { UploadStatusText.tr(it) }
        lines.forEach { assertNotNull(it) }
        assertEquals(3, lines.toSet().size)
        assertEquals("Sonuç buluta kaydedildi.", UploadStatusText.tr(UploadStatus.SAVED))
    }
}
