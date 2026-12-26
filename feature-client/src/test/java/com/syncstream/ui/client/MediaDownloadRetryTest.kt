package com.syncstream.ui.client

import com.syncstream.signaling.MediaDownloadResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDownloadRetryTest {

    @Test
    fun succeedsImmediatelyWithoutBackoff() = runTest {
        var attempts = 0
        val delays = mutableListOf<Long>()

        val result = downloadWithBoundedRetry(delayFn = { delays += it }) {
            attempts++
            MediaDownloadResult.Success
        }

        assertEquals(MediaDownloadResult.Success, result)
        assertEquals(1, attempts)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun haltsImmediatelyOnPermanentFailureWithZeroRetries() = runTest {
        var attempts = 0
        val delays = mutableListOf<Long>()

        val result = downloadWithBoundedRetry(delayFn = { delays += it }) {
            attempts++
            MediaDownloadResult.PermanentFailure(httpCode = 404, reason = "Not found")
        }

        assertTrue(result is MediaDownloadResult.PermanentFailure)
        assertEquals(1, attempts)
        assertTrue(delays.isEmpty())

        val uiErr = result.toDownloadError()
        assertTrue(uiErr.permanent)
        assertTrue(uiErr.message.contains("no longer available", ignoreCase = true))
    }

    @Test
    fun retriesTransientFailuresWithBoundedBackoffAndStops() = runTest {
        var attempts = 0
        val delays = mutableListOf<Long>()

        val result = downloadWithBoundedRetry(
            backoffDelaysMs = listOf(1_000L, 3_000L),
            delayFn = { delays += it },
        ) {
            attempts++
            MediaDownloadResult.TransientFailure(httpCode = 503, reason = "busy")
        }

        assertTrue(result is MediaDownloadResult.TransientFailure)
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 3_000L), delays)

        val uiErr = result.toDownloadError()
        assertFalse(uiErr.permanent)
        assertTrue(uiErr.message.contains("Retry", ignoreCase = true))
    }

    @Test
    fun recoversWhenRetryAttemptSucceeds() = runTest {
        var attempts = 0
        val delays = mutableListOf<Long>()

        val result = downloadWithBoundedRetry(
            backoffDelaysMs = listOf(1_000L, 3_000L),
            delayFn = { delays += it },
        ) {
            attempts++
            if (attempts < 2) {
                MediaDownloadResult.TransientFailure(reason = "timeout")
            } else {
                MediaDownloadResult.Success
            }
        }

        assertEquals(MediaDownloadResult.Success, result)
        assertEquals(2, attempts)
        assertEquals(listOf(1_000L), delays)
    }

    @Test
    fun mapsDiskFullPermanentFailureToStorageMessage() {
        val err = MediaDownloadResult.PermanentFailure(reason = "Not enough storage space").toDownloadError()
        assertTrue(err.permanent)
        assertTrue(err.message.contains("storage", ignoreCase = true))
    }
}
