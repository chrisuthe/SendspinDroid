package com.sendspindroid.sendspin.audio

import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * AudioSink backed by a real android.media.AudioTrack.
 *
 * All methods delegate directly to the underlying track with identical
 * semantics. Callers own AudioTrack construction (sample rate, channels,
 * bit depth, buffer size, transfer mode) and hand the built track in.
 *
 * @param track the underlying AudioTrack to wrap
 * @param bytesPerFrame bytes per frame of what [write] is given, used to
 *     expose bufferSizeInBytes; AudioTrack itself reports a frame count
 * @param packed24AsFloat the track plays float and [write] is given packed
 *     24 bit PCM (below API 31)
 */
class AudioTrackSink(
    private val track: AudioTrack,
    private val bytesPerFrame: Int,
    private val packed24AsFloat: Boolean = false,
) : AudioSink {

    private val ts = AudioTimestamp()

    // Grows to the largest write; only the write loop's thread touches it
    private var floats = FloatArray(0)

    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun stop() = track.stop()
    override fun flush() = track.flush()
    override fun release() = track.release()

    override fun write(buffer: ByteArray, offset: Int, size: Int): Int {
        if (!packed24AsFloat) return track.write(buffer, offset, size)
        val samples = size / 3
        if (floats.size < samples) floats = FloatArray(samples)
        PcmConvert.packed24ToFloat(buffer, offset, size, floats)
        val written = track.write(floats, 0, samples, AudioTrack.WRITE_BLOCKING)
        // Callers count the bytes they gave, not the floats the track took
        return if (written < 0) written else written * 3
    }

    override fun setVolume(gain: Float) {
        track.setVolume(gain)
    }

    override fun getTimestamp(): SinkTimestamp? =
        if (track.getTimestamp(ts)) SinkTimestamp(ts.framePosition, ts.nanoTime)
        else null

    override val playbackHeadPosition: Int
        get() = track.playbackHeadPosition

    override val state: Int
        get() = track.state

    override val playState: Int
        get() = track.playState

    override val bufferSizeInBytes: Int
        get() = track.bufferSizeInFrames * bytesPerFrame
}
