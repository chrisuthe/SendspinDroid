package com.sendspindroid.ui.main

import android.net.Uri
import androidx.media3.common.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which image the album art card shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArtworkSourceTest {
    private val small = byteArrayOf(1)
    private val full = byteArrayOf(1, 2, 3)
    private val uri = Uri.parse("http://server/1.jpg")

    private fun metadata(data: ByteArray?, uri: Uri?) = MediaMetadata.Builder()
        .setArtworkData(data, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        .setArtworkUri(uri)
        .build()

    @Test
    fun `the server's image is shown rather than the session's small copy`() {
        assertEquals(ArtworkSource.ByteArray(full), artworkSourceOf(metadata(small, null), full))
    }

    @Test
    fun `the session's image is shown when the server sent none`() {
        assertEquals(ArtworkSource.ByteArray(small), artworkSourceOf(metadata(small, null), null))
    }

    @Test
    fun `an image from a URL is not replaced by the server's`() {
        assertEquals(ArtworkSource.ByteArray(small), artworkSourceOf(metadata(small, uri), full))
        assertEquals(ArtworkSource.Uri(uri), artworkSourceOf(metadata(null, uri), full))
    }

    @Test
    fun `a track without art shows none, even while the last image is still held`() {
        assertNull(artworkSourceOf(metadata(null, null), full))
    }
}
