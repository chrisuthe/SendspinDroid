package com.sendspindroid.sendspin

import com.sendspindroid.sendspin.audio.AudioSink
import com.sendspindroid.sendspin.audio.FakeAudioSink
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync correction in closed loop, against roles/player/v1.md, "Correction
 * Quality" (spec 05a5142): an error past +/-1 ms that the 0.5% speed cap can
 * bring back within 10 seconds is soft-corrected, anything larger is
 * resynced in one shot, and the speed stays within +/-0.5% over any 150 ms.
 */
class SyncCorrectionTest {

    private val bytesPerFrame = 4

    /** A soft correction step: [frames] dropped (positive) or repeated (negative) at output frame [at]. */
    private class Step(val at: Long, val frames: Int)

    /** Finds the steps in what the player actually writes, chunk by chunk. */
    private inner class RecordingSink(val fake: FakeAudioSink = FakeAudioSink()) : AudioSink by fake {
        val steps = ArrayList<Step>()
        var outputFrames = 0L
        private var nextOffset = 0

        fun beginChunk() {
            nextOffset = 0
        }

        fun endChunk(bytes: Int) = skipTo(bytes)

        private fun skipTo(offset: Int) {
            if (offset > nextOffset) steps.add(Step(outputFrames, (offset - nextOffset) / bytesPerFrame))
            nextOffset = maxOf(nextOffset, offset)
        }

        override fun write(buffer: ByteArray, offset: Int, size: Int): Int {
            if (offset < nextOffset) {
                steps.add(Step(outputFrames, -size / bytesPerFrame))
            } else {
                skipTo(offset)
                nextOffset += size
            }
            outputFrames += size / bytesPerFrame
            return size
        }
    }

    private class Result(
        val resyncs: Long,
        /** From the error's start until the true error is within +/-1 ms for good, in seconds. */
        val recoveredAfter: Double,
        val worstErrorUs: Long,
        val steps: List<Step>,
    )

    /**
     * Plays [seconds] of chunks. After 5 s in sync the output turns [stepUs]
     * late (early if negative) and stays so; or it is [startErrorUs] late from
     * the start. Its timestamps jitter by [jitterUs], and there are none for
     * the first [noTimestampsFor] seconds. The start leaves out the first
     * [startSkipFrames], as start gating does for a head that is late.
     */
    private fun play(
        stepUs: Long,
        sampleRate: Int = 48_000,
        seconds: Int = 25,
        chunkMs: Int = 20,
        startErrorUs: Long = 0L,
        startSkipFrames: Long = 0L,
        noTimestampsFor: Double = 0.0,
        jitterUs: () -> Long = { 0L },
    ): Result {
        val chunkFrames = sampleRate * chunkMs / 1000
        val chunkUs = chunkMs * 1_000L
        var nowUs = 10_000_000L
        val filter = SendspinTimeFilter().apply {
            addMeasurement(0L, 1_000L, 1L)
            addMeasurement(0L, 1_000L, 2L)
        }
        val sink = RecordingSink()
        val player = SyncAudioPlayer(
            filter, sampleRate, 2, 16, nowNs = { nowUs * 1000 }, sinkFactory = { _, _, _, _ -> sink }
        )
        fun field(name: String) = SyncAudioPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }
        field("audioSink").set(player, sink)
        field("playbackState").set(player, PlaybackState.PLAYING)
        field("playingStateEnteredAtUs").set(player, nowUs)
        val written = field("totalFramesWritten").get(player) as AtomicLong
        written.set((nowUs + 250_000 + chunkUs) * sampleRate / 1_000_000)
        val firstServerTimeUs = nowUs + 270_000
        field("snapDropFrames").set(player, startSkipFrames)
        val chunkClass = Class.forName("com.sendspindroid.sendspin.SyncAudioPlayer\$AudioChunk")
        val newChunk = chunkClass.declaredConstructors.first().apply { isAccessible = true }
        val playChunk = SyncAudioPlayer::class.java.getDeclaredMethod("playChunkWithCorrection", chunkClass)
            .apply { isAccessible = true }

        val stepAt = 5_000 / chunkMs
        val errorFrom = if (startErrorUs != 0L) 0 else stepAt
        var lastOutside = errorFrom - 1
        var worst = 0L
        for (k in 0 until seconds * 1000 / chunkMs) {
            nowUs += chunkUs
            val shiftUs = startErrorUs + if (k >= stepAt) stepUs else 0L
            val tsUs = nowUs - 5_000
            if (k * chunkMs < noTimestampsFor * 1000) {
                sink.fake.scriptTimestamp(null)
            } else {
                sink.fake.scriptTimestamp(tsUs * sampleRate / 1_000_000, (tsUs + shiftUs + jitterUs()) * 1000)
            }
            // written holds the 20 ms ahead of the first chunk whatever its length
            val serverTimeUs = firstServerTimeUs + k * chunkUs - 20_000 + chunkUs
            val trueErrorUs = written.get() * 1_000_000 / sampleRate + shiftUs - serverTimeUs
            worst = maxOf(worst, abs(trueErrorUs))
            if (k >= errorFrom && abs(trueErrorUs) > 1_000) lastOutside = k
            sink.beginChunk()
            val pcm = ByteArray(chunkFrames * bytesPerFrame) { 0x42 }
            playChunk.invoke(player, newChunk.newInstance(serverTimeUs, pcm, chunkFrames))
            sink.endChunk(pcm.size)
        }
        val resyncs = player.getStats().syncCorrections
        return Result(resyncs, (lastOutside + 1 - errorFrom) * chunkMs / 1000.0, worst, sink.steps)
    }

    private fun correlatedJitter(sdUs: Double, tauSeconds: Double): () -> Long {
        val random = Random(7)
        val a = exp(-0.02 / tauSeconds)
        var x = 0.0
        return {
            x = a * x + random.nextGaussian() * sdUs * sqrt(1 - a * a)
            x.toLong()
        }
    }

    /** The most the steps change the speed over any 150 ms of output. */
    private fun worstSpeedDeviation(steps: List<Step>, sampleRate: Int): Double {
        val window = sampleRate * 150L / 1000
        var worst = 0
        for (i in steps.indices) {
            var net = 0
            var j = i
            while (j < steps.size && steps[j].at < steps[i].at + window) {
                net += steps[j].frames
                worst = maxOf(worst, abs(net))
                j++
            }
        }
        return worst.toDouble() / window
    }

    @Test
    fun `an error the speed cap can recover in 10 s is corrected without a resync`() {
        for (stepUs in listOf(1_500L, 5_000L, -5_000L, 12_000L, 20_000L, -20_000L, 45_000L, -45_000L, 49_000L)) {
            val result = play(stepUs)
            assertEquals("resyncs for ${stepUs}us", 0L, result.resyncs)
            assertTrue("${stepUs}us took ${result.recoveredAfter} s", result.recoveredAfter <= 10.0)
        }
    }

    @Test
    fun `an error the speed cap cannot recover in 10 s is resynced at once`() {
        for (stepUs in listOf(52_000L, -52_000L, 60_000L, -60_000L, 300_000L)) {
            val result = play(stepUs)
            assertTrue("${stepUs}us was not resynced", result.resyncs >= 1L)
            assertTrue("${stepUs}us took ${result.recoveredAfter} s", result.recoveredAfter <= 2.0)
        }
    }

    @Test
    fun `the speed stays within half a percent over any 150 ms`() {
        for (sampleRate in listOf(44_100, 48_000, 96_000, 192_000)) {
            // Enough to need all the speed there is
            for (stepUs in listOf(49_500L, -49_500L)) {
                val result = play(stepUs, sampleRate)
                assertEquals("resyncs at $sampleRate Hz for ${stepUs}us", 0L, result.resyncs)
                val worst = worstSpeedDeviation(result.steps, sampleRate)
                assertTrue("$worst at $sampleRate Hz for ${stepUs}us", worst <= 0.005)
                assertTrue("the cap is put to use: $worst at $sampleRate Hz", worst > 0.0049)
            }
        }
    }

    @Test
    fun `the speed changes no more than an error needs`() {
        for (sign in listOf(1, -1)) {
            // 5 ms comes back at the lowest rate: one frame per 20 ms, so at most 8 in 150 ms
            assertTrue(worstSpeedDeviation(play(sign * 5_000L).steps, 48_000) <= 8 / 7_200.0)
            // 20 ms needs about 0.2%
            val worst = worstSpeedDeviation(play(sign * 20_000L).steps, 48_000)
            assertTrue("$worst", worst in 0.0015..0.003)
        }
    }

    @Test
    fun `an error is corrected wherever the steps fall in the chunks`() {
        // A step that fell due within the first frames of a chunk had nothing
        // in front of it to keep, and with chunks as long as the spacing so
        // did every step after it
        for (sampleRate in listOf(44_100, 48_000, 96_000, 192_000)) {
            for (skip in listOf(0L, 1L, 2L, 3L, 4L, 5L, 480L)) {
                for (stepUs in listOf(5_000L, -5_000L)) {
                    val result = play(stepUs, sampleRate, startSkipFrames = skip)
                    assertTrue(
                        "${stepUs}us at $sampleRate Hz, $skip frames skipped: ${result.recoveredAfter} s",
                        result.recoveredAfter <= 10.0
                    )
                }
            }
        }
    }

    @Test
    fun `an error is corrected whatever the chunk length`() {
        for (chunkMs in listOf(10, 15, 24, 60, 100, 150)) {
            for (stepUs in listOf(5_000L, -20_000L, 45_000L)) {
                val result = play(stepUs, chunkMs = chunkMs)
                assertEquals("${stepUs}us, $chunkMs ms chunks", 0L, result.resyncs)
                assertTrue("${stepUs}us, $chunkMs ms chunks: ${result.recoveredAfter} s", result.recoveredAfter <= 10.0)
                val worst = worstSpeedDeviation(result.steps, 48_000)
                assertTrue("$worst, $chunkMs ms chunks", worst <= 0.005)
            }
        }
    }

    @Test
    fun `an error from the start is resynced in one shot`() {
        // "on a new connection, stream/start [...] or recovery from underrun,
        // snap to the correct position in one shot instead of soft-correcting"
        for (startErrorUs in listOf(5_000L, -5_000L, 20_000L, -45_000L, 45_000L)) {
            val result = play(stepUs = 0L, startErrorUs = startErrorUs)
            assertEquals("resyncs for ${startErrorUs}us", 1L, result.resyncs)
            assertTrue("${startErrorUs}us took ${result.recoveredAfter} s", result.recoveredAfter <= 1.0)
        }
    }

    @Test
    fun `a start without timestamps is resynced in one shot when they appear`() {
        // Placed from the playback head, so it is late by the latency below
        // the mixer until a timestamp shows that
        val result = play(stepUs = 0L, startErrorUs = 30_000L, noTimestampsFor = 3.0)
        assertEquals(1L, result.resyncs)
        assertTrue("took ${result.recoveredAfter} s", result.recoveredAfter <= 4.0)
    }

    @Test
    fun `the start is judged by its readings together`() {
        // The 26th reading, the first after the grace period, is the one the
        // resync comes with: 4 ms off, it does not size it
        var readings = 0
        val result = play(stepUs = 0L, startErrorUs = 5_000L, jitterUs = { if (readings++ == 25) 4_000L else 0L })
        assertEquals(1L, result.resyncs)
        assertTrue("took ${result.recoveredAfter} s", result.recoveredAfter <= 1.0)
    }

    @Test
    fun `a start is not resynced when its last reading disagrees`() {
        for (wildUs in listOf(20_000L, -20_000L)) {
            var readings = 0
            val result = play(stepUs = 0L, jitterUs = { if (readings++ < 25) wildUs else 0L })
            assertEquals("${wildUs}us", 0L, result.resyncs)
        }
    }

    @Test
    fun `only the start is resynced for a small error`() {
        // In sync once, the same error is soft-corrected
        assertEquals(1L, play(stepUs = 20_000L, startErrorUs = 20_000L).resyncs)
        assertEquals(0L, play(stepUs = 20_000L).resyncs)
    }

    @Test
    fun `two wild readings do not resync`() {
        for (wildUs in listOf(200_000L, -200_000L)) {
            var readings = 0
            val result = play(stepUs = 0L, jitterUs = { if (readings++ in 300..301) wildUs else 0L })
            assertEquals(0L, result.resyncs)
            assertTrue("true error reached ${result.worstErrorUs}us", result.worstErrorUs < 1_000L)
        }
    }

    @Test
    fun `the speed drops back once the error is inside the floor`() {
        // The last 1 ms of a 20 ms error, down to the dead band, goes at one
        // frame per 20 ms again
        val last = play(20_000L).steps.takeLast(30)
        val closest = last.zipWithNext { a, b -> b.at - a.at }.min()
        assertTrue("steps $closest frames apart", closest >= 959)
    }

    @Test
    fun `a reading from before corrections start does not set their speed`() {
        // The first timestamp is 45 ms off, in the 500 ms that corrections are
        // held back for; the error that stays is 0.9 ms
        var readings = 0
        val result = play(stepUs = 0L, jitterUs = { if (readings++ == 0) 45_000L else 900L })
        assertTrue(result.steps.isNotEmpty())
        val worst = worstSpeedDeviation(result.steps, 48_000)
        assertTrue("$worst", worst <= 8 / 7_200.0)
    }

    @Test
    fun `a sample rate no output has does not throw`() {
        // The rate is the server's word (stream/start), and the player is made
        // on the main thread: initialize() is what refuses the format.
        for (sampleRate in listOf(-1, 0, 1, 1_000, 1_333, 8_000)) {
            SyncAudioPlayer(SendspinTimeFilter(), sampleRate, 2, 16)
        }
    }

    @Test
    fun `jittery timestamps do not cause resyncs`() {
        // As reported in #383: 40 one-shot resyncs in 20 s with several ms of jitter
        val result = play(stepUs = 0L, seconds = 60, jitterUs = correlatedJitter(4_000.0, 0.2))
        assertTrue("${result.resyncs} resyncs, where a start may have one", result.resyncs <= 1L)
        assertTrue("true error reached ${result.worstErrorUs}us", result.worstErrorUs < 5_000L)
    }
}
