package com.syncstream.signaling

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class MediaDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeResponse(
        override val responseCode: Int,
        private val bytes: ByteArray = ByteArray(0),
        override val contentLengthLong: Long = bytes.size.toLong(),
        private val streamFactory: (() -> InputStream)? = null,
    ) : MediaHttpResponse {
        override fun openInputStream(): InputStream = streamFactory?.invoke() ?: ByteArrayInputStream(bytes)
        override fun close() = Unit
    }

    @Test
    fun `HTTP 416 deletes stale part file and retries from byte zero`() = runBlocking {
        val dest = File(tempFolder.root, "shared_photo")
        val part = File(tempFolder.root, "shared_photo.part").apply { writeText("stale-oversized-part-data") }
        val fullPayload = "fresh-payload".toByteArray()
        val seenResumeOffsets = mutableListOf<Long>()

        val result = MediaDownloader.download(dest) { resumeFrom ->
            seenResumeOffsets += resumeFrom
            if (resumeFrom > 0L) {
                FakeResponse(responseCode = 416)
            } else {
                FakeResponse(responseCode = 200, bytes = fullPayload)
            }
        }

        assertEquals(MediaDownloadResult.Success, result)
        assertEquals(listOf(part.name.length.let { 25L }, 0L), seenResumeOffsets)
        assertFalse(part.exists())
        assertArrayEquals(fullPayload, dest.readBytes())
    }

    @Test
    fun `HTTP 200 restart deletes stale part before writing fresh content`() = runBlocking {
        val dest = File(tempFolder.root, "shared_doc")
        val part = File(tempFolder.root, "shared_doc.part").apply { writeText("old-longer-stale-bytes-123456") }
        val payload = "short".toByteArray()

        val result = MediaDownloader.download(dest) { _ ->
            FakeResponse(responseCode = 200, bytes = payload)
        }

        assertEquals(MediaDownloadResult.Success, result)
        assertFalse(part.exists())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `HTTP 206 appends remaining bytes to existing part file`() = runBlocking {
        val dest = File(tempFolder.root, "shared_pdf")
        val part = File(tempFolder.root, "shared_pdf.part").apply { writeBytes("hello ".toByteArray()) }
        val rest = "world!".toByteArray()
        val progress = mutableListOf<Pair<Long, Long>>()

        val result = MediaDownloader.download(dest, onProgress = { r, t -> progress += r to t }) { resumeFrom ->
            assertEquals(6L, resumeFrom)
            FakeResponse(responseCode = 206, bytes = rest)
        }

        assertEquals(MediaDownloadResult.Success, result)
        assertFalse(part.exists())
        assertArrayEquals("hello world!".toByteArray(), dest.readBytes())
        assertEquals(12L to 12L, progress.last())
    }

    @Test
    fun `HTTP 403 and 404 return PermanentFailure and 404 removes stale part`() = runBlocking {
        val dest403 = File(tempFolder.root, "shared_403")
        val r403 = MediaDownloader.download(dest403) { FakeResponse(responseCode = 403) }
        assertTrue(r403 is MediaDownloadResult.PermanentFailure)
        assertEquals(403, (r403 as MediaDownloadResult.PermanentFailure).httpCode)

        val dest404 = File(tempFolder.root, "shared_404")
        val part404 = File(tempFolder.root, "shared_404.part").apply { writeText("partial") }
        val r404 = MediaDownloader.download(dest404) { FakeResponse(responseCode = 404) }
        assertTrue(r404 is MediaDownloadResult.PermanentFailure)
        assertEquals(404, (r404 as MediaDownloadResult.PermanentFailure).httpCode)
        assertFalse(part404.exists())
    }

    @Test
    fun `ENOSPC disk full IOException returns PermanentFailure`() = runBlocking {
        val dest = File(tempFolder.root, "shared_big")
        val result = MediaDownloader.download(dest) {
            FakeResponse(
                responseCode = 200,
                contentLengthLong = 100L,
                streamFactory = {
                    object : InputStream() {
                        override fun read(): Int = throw IOException("write failed: ENOSPC (No space left on device)")
                    }
                },
            )
        }

        assertTrue(result is MediaDownloadResult.PermanentFailure)
        assertTrue((result as MediaDownloadResult.PermanentFailure).reason.contains("storage", ignoreCase = true))
    }

    @Test
    fun `short read and HTTP 503 return TransientFailure`() = runBlocking {
        val destShort = File(tempFolder.root, "shared_short")
        val rShort = MediaDownloader.download(destShort) {
            FakeResponse(responseCode = 200, bytes = "abc".toByteArray(), contentLengthLong = 10L)
        }
        assertTrue(rShort is MediaDownloadResult.TransientFailure)

        val dest503 = File(tempFolder.root, "shared_503")
        val r503 = MediaDownloader.download(dest503) { FakeResponse(responseCode = 503) }
        assertTrue(r503 is MediaDownloadResult.TransientFailure)
        assertEquals(503, (r503 as MediaDownloadResult.TransientFailure).httpCode)
    }
}
