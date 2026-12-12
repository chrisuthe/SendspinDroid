package com.sendspindroid.sendspin

import com.sendspindroid.sendspin.audio.AudioSink
import com.sendspindroid.sendspin.audio.FakeAudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The correction step and the writes at the rates hi-res output adds. */
class SyncAudioPlayerRateTest {

    private fun player(sampleRate: Int, bitDepth: Int, sink: AudioSink = FakeAudioSink()) =
        SyncAudioPlayer(
            timeFilter = SendspinTimeFilter(),
            sampleRate = sampleRate,
            channels = 2,
            bitDepth = bitDepth,
            sinkFactory = { _, _, _, _ -> sink },
        )

    private fun intField(player: SyncAudioPlayer, name: String): Int =
        SyncAudioPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(player)

    @Test
    fun `a correction step stays near 21us at every rate`() {
        val frames = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
            .map { intField(player(it, 16), "correctionFrames") }

        assertEquals(listOf(1, 1, 2, 2, 4, 4), frames)
    }

    @Test
    fun `24 bit 192 kHz audio is written in whole frames and none is lost`() {
        val sink = FakeAudioSink()
        val player = player(192_000, 24, sink)
        val chunk = ByteArray(3_840 * 6) // 20 ms
        val write = SyncAudioPlayer::class.java
            .getDeclaredMethod("writeWithCorrection", AudioSink::class.java, ByteArray::class.java, Int::class.java)
            .apply { isAccessible = true }

        val written = write.invoke(player, sink, chunk, 0) as Int

        assertEquals(6, player.bytesPerFrame)
        assertEquals(chunk.size, written)
        assertTrue(sink.writes.all { it.size % 6 == 0 })
        assertEquals(chunk.size.toLong(), sink.totalBytesWritten.get())
    }
}
