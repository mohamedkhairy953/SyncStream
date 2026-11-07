package com.syncstream.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** [MediaKinds.kindForMime] drives how each picked document is presented to the room. */
class MediaKindsTest {

    @Test
    fun `media mime families map to their kinds`() {
        assertEquals(MediaKinds.VIDEO, MediaKinds.kindForMime("video/mp4"))
        assertEquals(MediaKinds.AUDIO, MediaKinds.kindForMime("audio/mpeg"))
        assertEquals(MediaKinds.IMAGE, MediaKinds.kindForMime("image/jpeg"))
        assertEquals(MediaKinds.PDF, MediaKinds.kindForMime("application/pdf"))
    }

    @Test
    fun `everything else is a plain file`() {
        assertEquals(MediaKinds.FILE, MediaKinds.kindForMime("application/zip"))
        assertEquals(MediaKinds.FILE, MediaKinds.kindForMime("text/plain"))
        assertEquals(MediaKinds.FILE, MediaKinds.kindForMime("application/octet-stream"))
        assertEquals(MediaKinds.FILE, MediaKinds.kindForMime(""))
        assertEquals(MediaKinds.FILE, MediaKinds.kindForMime(null))
    }

    @Test
    fun `case and parameters are ignored`() {
        assertEquals(MediaKinds.VIDEO, MediaKinds.kindForMime("Video/QuickTime"))
        assertEquals(MediaKinds.PDF, MediaKinds.kindForMime("application/PDF; charset=binary"))
        assertEquals(MediaKinds.IMAGE, MediaKinds.kindForMime(" image/png "))
    }

    @Test
    fun `picker filter accepts every type`() {
        assertEquals(listOf("*/*"), MediaKinds.ALL_MIME_TYPES.toList())
    }
}
