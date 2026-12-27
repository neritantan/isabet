package org.isabet.core

/**
 * The upload line on the result screen, in the user's language (Turkish only
 * for now, like the alert texts). Null: show nothing. That is the case without
 * settings ([UploadStatus.DISABLED]), so that the screen stays as it was
 * without a key, and while the send is still running.
 */
object UploadStatusText {
    fun tr(status: UploadStatus?): String? = when (status) {
        null, UploadStatus.DISABLED -> null
        UploadStatus.SAVED -> "Sonuç buluta kaydedildi."
        UploadStatus.QUEUED -> "Sonuç şu an gönderilemedi. Telefonda saklandı; uygulama bir sonraki açılışta yeniden gönderecek."
        UploadStatus.REJECTED -> "Sonuç buluta gönderilemedi ve yeniden denenmeyecek."
    }
}
