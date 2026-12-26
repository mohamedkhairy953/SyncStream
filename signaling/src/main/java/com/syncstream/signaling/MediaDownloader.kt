package com.syncstream.signaling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection

/** Outcome of a discrete `/media` download attempt. */
sealed interface MediaDownloadResult {
    data object Success : MediaDownloadResult

    /** Non-retryable failure (e.g. HTTP 403/404 or disk full); caller should halt auto-retries. */
    data class PermanentFailure(
        val httpCode: Int? = null,
        val reason: String,
    ) : MediaDownloadResult

    /** Retryable failure (transient network drop, 5xx, short read); caller may retry with backoff. */
    data class TransientFailure(
        val httpCode: Int? = null,
        val reason: String,
    ) : MediaDownloadResult
}

internal interface MediaHttpResponse : Closeable {
    val responseCode: Int
    val contentLengthLong: Long
    fun openInputStream(): InputStream
}

/**
 * Pure transfer engine behind [SignalingClient.downloadMediaResult]. Handles HTTP 206 resume,
 * HTTP 200 full-restart cleanup, HTTP 416 stale `.part` recovery (delete + single clean retry),
 * and permanent vs. transient failure classification.
 */
internal object MediaDownloader {

    const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private const val BUFFER_BYTES = 64 * 1024

    suspend fun download(
        destFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
        openRequest: suspend (resumeFrom: Long) -> MediaHttpResponse,
    ): MediaDownloadResult {
        val tmpFile = File(destFile.parentFile, "${destFile.name}.part")
        var retriedAfter416 = false

        while (true) {
            val resumeFrom = tmpFile.length().takeIf { it > 0L } ?: 0L
            val response = try {
                openRequest(resumeFrom)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return classifyThrowable(t)
            }

            try {
                val code = response.responseCode

                if (code == HTTP_RANGE_NOT_SATISFIABLE) {
                    runCatching { tmpFile.delete() }
                    if (!retriedAfter416) {
                        retriedAfter416 = true
                        continue
                    }
                    return MediaDownloadResult.TransientFailure(code, "Range not satisfiable")
                }

                val resumed = code == HttpURLConnection.HTTP_PARTIAL && resumeFrom > 0L
                if (code != HttpURLConnection.HTTP_OK && !resumed) {
                    return classifyHttpError(code, tmpFile)
                }

                // Server ignored Range and sent a full 200 response: drop any stale .part first.
                if (!resumed && tmpFile.exists()) {
                    runCatching { tmpFile.delete() }
                }

                val offset = if (resumed) resumeFrom else 0L
                val remaining = response.contentLengthLong
                val total = if (remaining < 0L) -1L else offset + remaining

                response.openInputStream().use { input ->
                    FileOutputStream(tmpFile, /* append = */ resumed).use { output ->
                        val buf = ByteArray(BUFFER_BYTES)
                        var downloaded = offset
                        onProgress(downloaded, total)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, total)
                        }
                        output.flush()
                        if (total >= 0L && downloaded != total) {
                            return MediaDownloadResult.TransientFailure(
                                httpCode = code,
                                reason = "Short read ($downloaded/$total bytes)",
                            )
                        }
                    }
                }

                if (destFile.exists()) destFile.delete()
                return if (tmpFile.renameTo(destFile)) {
                    MediaDownloadResult.Success
                } else {
                    MediaDownloadResult.TransientFailure(reason = "Failed to finalize downloaded file")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return classifyThrowable(t)
            } finally {
                runCatching { response.close() }
            }
        }
    }

    private fun classifyHttpError(code: Int, tmpFile: File): MediaDownloadResult = when (code) {
        HttpURLConnection.HTTP_UNAUTHORIZED,
        HttpURLConnection.HTTP_FORBIDDEN -> {
            MediaDownloadResult.PermanentFailure(code, "Access denied (HTTP $code)")
        }
        HttpURLConnection.HTTP_NOT_FOUND,
        HttpURLConnection.HTTP_GONE -> {
            runCatching { tmpFile.delete() }
            MediaDownloadResult.PermanentFailure(code, "Item no longer available (HTTP $code)")
        }
        else -> MediaDownloadResult.TransientFailure(code, "HTTP $code")
    }

    private fun classifyThrowable(t: Throwable): MediaDownloadResult {
        if (isDiskFull(t)) {
            return MediaDownloadResult.PermanentFailure(reason = "Not enough storage space")
        }
        return MediaDownloadResult.TransientFailure(reason = t.message ?: t::class.simpleName ?: "Download failed")
    }

    internal fun isDiskFull(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is IOException) {
                val msg = cur.message?.lowercase().orEmpty()
                if (
                    msg.contains("enospc") ||
                    msg.contains("no space left") ||
                    msg.contains("not enough space") ||
                    msg.contains("disk full")
                ) {
                    return true
                }
            }
            cur = cur.cause
        }
        return false
    }
}
