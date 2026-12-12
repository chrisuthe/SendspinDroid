package com.sendspindroid.sendspin.decoder

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import io.mockk.every
import io.mockk.mockk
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
    fun `32 bit output of a 24 bit stream keeps the top three bytes`() {
        assertArrayEquals(
            byteArrayOf(0x56, 0x34, 0x12),
            toStreamDepth(byteArrayOf(0x78, 0x56, 0x34, 0x12), AudioFormat.ENCODING_PCM_32BIT, 24),
        )
    }

    @Test
    fun `output in an encoding that cannot be converted is dropped, never played as is`() {
        assertEquals(0, toStreamDepth(ByteArray(8), AudioFormat.ENCODING_PCM_8BIT, 24).size)
    }

    @Test
    fun `before the codec has announced its format the decoder asks the codec`() {
        val format = mockk<MediaFormat> {
            every { containsKey(MediaFormat.KEY_PCM_ENCODING) } returns true
            every { getInteger(MediaFormat.KEY_PCM_ENCODING) } returns AudioFormat.ENCODING_PCM_FLOAT
        }
        val decoder = FlacDecoder()
        FlacDecoder::class.java.getDeclaredField("bitDepth").apply { isAccessible = true }.setInt(decoder, 24)
        MediaCodecDecoder::class.java.getDeclaredField("mediaCodec").apply { isAccessible = true }
            .set(decoder, mockk<MediaCodec> { every { outputFormat } returns format })
        val convert = FlacDecoder::class.java.getDeclaredMethod("atStreamDepth", List::class.java)
            .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val out = convert.invoke(decoder, listOf(DecodedAudio(0L, ByteArray(8)))) as List<DecodedAudio>

        assertEquals(6, out.single().pcm.size)
    }

    @Test
    fun `16 bit stream is untouched`() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        assertSame(pcm, toStreamDepth(pcm, AudioFormat.ENCODING_PCM_16BIT, 16))
    }
}
