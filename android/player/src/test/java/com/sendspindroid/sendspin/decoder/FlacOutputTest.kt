package com.sendspindroid.sendspin.decoder

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class FlacOutputTest {

    @Test
    fun `float output of a 24 bit stream is packed`() {
        assertEquals(6, toStreamDepth(ByteArray(8), AudioFormat.ENCODING_PCM_FLOAT, 24).size)
    }

    @Test
    fun `16 bit output of a 24 bit stream is padded`() {
        assertArrayEquals(
            byteArrayOf(0, 0x34, 0x12),
            toStreamDepth(byteArrayOf(0x34, 0x12), AudioFormat.ENCODING_PCM_16BIT, 24),
        )
    }

    @Test
    fun `16 bit stream is untouched`() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        assertSame(pcm, toStreamDepth(pcm, AudioFormat.ENCODING_PCM_16BIT, 16))
    }
}
