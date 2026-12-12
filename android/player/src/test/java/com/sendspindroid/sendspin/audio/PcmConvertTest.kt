package com.sendspindroid.sendspin.audio

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmConvertTest {

    private fun floatBytes(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    @Test
    fun `packed 24 bit converts to float exactly`() {
        val src = byteArrayOf(-1, -1, 127, 0, 0, -128, 1, 0, 0)
        val dst = FloatArray(3)

        assertEquals(3, PcmConvert.packed24ToFloat(src, 0, src.size, dst))

        assertArrayEquals(floatArrayOf(8388607f / 8388608f, -1f, 1f / 8388608f), dst, 0f)
        assertArrayEquals(src, PcmConvert.floatLeToPacked24(floatBytes(dst)))
    }

    @Test
    fun `packed 24 bit converts from an offset`() {
        val dst = FloatArray(1)

        assertEquals(1, PcmConvert.packed24ToFloat(byteArrayOf(9, 9, 9, 0, 0, 64), 3, 3, dst))

        assertArrayEquals(floatArrayOf(0.5f), dst, 0f)
    }

    @Test
    fun `over-range floats clamp`() {
        assertArrayEquals(
            byteArrayOf(-1, -1, 127, 0, 0, -128),
            PcmConvert.floatLeToPacked24(floatBytes(floatArrayOf(1.5f, -1.5f))),
        )
    }

    @Test
    fun `16 bit pads to 24 bit`() {
        assertArrayEquals(byteArrayOf(0, 0x34, 0x12), PcmConvert.pcm16ToPacked24(byteArrayOf(0x34, 0x12)))
    }

    @Test
    fun `encodings by api level`() {
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, trackEncodingFor(16, 30))
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, trackEncodingFor(24, 30))
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, trackEncodingFor(24, 31))
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, trackEncodingFor(32, 31))
        assertNull(trackEncodingFor(32, 30))
    }
}
