package com.syncstream.ui.client

import com.syncstream.signaling.MediaDownloadResult
import kotlinx.coroutines.delay

/** Failure state surfaced on [ClientScreen] when a discrete item download stops. */
sealed interface MediaDownloadError {
    val message: String
    val permanent: Boolean

    data class Transient(override val message: String) : MediaDownloadError {
        override val permanent: Boolean = false
    }

    data class Permanent(override val message: String) : MediaDownloadError {
        override val permanent: Boolean = true
    }
}

internal val MEDIA_DOWNLOAD_BACKOFF_MS = listOf(1_000L, 3_000L)

/**
 * Runs [attempt] with bounded exponential backoff for [MediaDownloadResult.TransientFailure] and
 * halts immediately (zero retries) on [MediaDownloadResult.PermanentFailure] or
 * [MediaDownloadResult.Success].
 */
internal suspend fun downloadWithBoundedRetry(
    backoffDelaysMs: List<Long> = MEDIA_DOWNLOAD_BACKOFF_MS,
    delayFn: suspend (Long) -> Unit = ::delay,
    attempt: suspend () -> MediaDownloadResult,
): MediaDownloadResult {
    var result = attempt()
    for (waitMs in backoffDelaysMs) {
        if (result !is MediaDownloadResult.TransientFailure) return result
        delayFn(waitMs)
        result = attempt()
    }
    return result
}

internal fun MediaDownloadResult.toDownloadError(): MediaDownloadError = when (this) {
    is MediaDownloadResult.PermanentFailure -> {
        val friendly = when {
            reason.contains("storage", ignoreCase = true) -> "Not enough storage space on this device."
            httpCode == 404 || httpCode == 410 -> "This item is no longer available from the host."
            httpCode == 401 || httpCode == 403 -> "Access to this item was denied by the host."
            else -> "Couldn't download this item ($reason)."
        }
        MediaDownloadError.Permanent(friendly)
    }
    is MediaDownloadResult.TransientFailure -> {
        MediaDownloadError.Transient("Couldn't download from the host. Check your Wi-Fi connection and tap Retry.")
    }
    MediaDownloadResult.Success -> {
        MediaDownloadError.Transient("Download finished without a readable file. Tap Retry.")
    }
}
