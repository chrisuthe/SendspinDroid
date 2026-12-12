package com.sendspindroid.sendspin.decoder

import android.media.AudioFormat
import android.media.MediaFormat
import android.util.Log
import com.sendspindroid.sendspin.audio.PcmConvert
import java.nio.ByteBuffer

/**
 * FLAC audio decoder using Android MediaCodec.
 *
 * FLAC is a lossless compression codec. Each frame can be decoded independently,
 * making it well-suited for streaming applications.
 *
 * The codec_header from stream/start should contain the FLAC STREAMINFO metadata
 * block, which is required by MediaCodec as CSD-0 (Codec Specific Data).
 *
 * MediaCodec puts out 16-bit PCM unless asked otherwise, so a deeper stream
 * asks for float, and whatever comes out is brought to the stream's depth:
 * the player is built for that depth.
 */
class FlacDecoder : MediaCodecDecoder(MediaFormat.MIMETYPE_AUDIO_FLAC) {

    companion object {
        private const val TAG = "FlacDecoder"

        // A hi-res FLAC frame outgrows the decoder's default input buffer
        private const val HI_RES_MAX_INPUT_BYTES = 262_144
    }

    private var sampleRate = 48_000
    private var bitDepth = 16

    override fun configureFormat(
        format: MediaFormat,
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
        codecHeader: ByteArray?
    ) {
        this.sampleRate = sampleRate
        this.bitDepth = bitDepth
        if (bitDepth > 16) {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, HI_RES_MAX_INPUT_BYTES)
        }
        // FLAC requires the STREAMINFO metadata block as CSD-0
        // This 34-byte block contains:
        // - Minimum/maximum block size
        // - Minimum/maximum frame size
        // - Sample rate, channels, bits per sample
        // - Total samples
        // - MD5 signature
        if (codecHeader != null && codecHeader.isNotEmpty()) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(codecHeader))
            Log.d(TAG, "Set FLAC STREAMINFO from codec_header (${codecHeader.size} bytes)")
        } else {
            // Some servers may not send codec_header - MediaCodec may still work
            // if it can parse the STREAMINFO from the first frame
            Log.w(TAG, "No codec_header provided for FLAC - decoder may fail")
        }
    }

    /**
     * A chunk can carry more than one frame, and the platform decoder takes
     * one frame per input buffer: each goes in on its own, at its own time.
     */
    override fun decode(compressedData: ByteArray, timestampUs: Long): List<DecodedAudio> {
        val frames = FlacFrames.split(compressedData, timestampUs, sampleRate)
        if (frames.size == 1) return atStreamDepth(super.decode(compressedData, timestampUs))
        return atStreamDepth(frames.flatMap { super.decode(it.data, it.timestampUs) })
    }

    override fun drain(): List<DecodedAudio> = atStreamDepth(super.drain())

    private fun atStreamDepth(decoded: List<DecodedAudio>): List<DecodedAudio> {
        if (bitDepth <= 16) return decoded
        // The codec names its encoding only when it is not 16-bit. Ask it if
        // it has not announced a format yet: it was asked for float.
        val output = outputFormat ?: mediaCodec?.outputFormat
        val encoding = if (output != null && output.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            output.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        return decoded.map { DecodedAudio(it.timestampUs, toStreamDepth(it.pcm, encoding, bitDepth)) }
    }
}

/**
 * [pcm], as the codec put it out in [outputEncoding], in the layout of a
 * stream of [bitDepth]. Only a 24 bit stream needs anything done: a codec that
 * put out packed 24 bit already has it, and the others are converted so their
 * bytes are not read as 24 bit samples. An encoding that cannot be converted
 * gives nothing: silence, never noise.
 */
internal fun toStreamDepth(pcm: ByteArray, outputEncoding: Int, bitDepth: Int): ByteArray {
    if (bitDepth != 24) return pcm
    return when (outputEncoding) {
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> pcm
        AudioFormat.ENCODING_PCM_FLOAT -> PcmConvert.floatLeToPacked24(pcm)
        AudioFormat.ENCODING_PCM_16BIT -> PcmConvert.pcm16ToPacked24(pcm)
        AudioFormat.ENCODING_PCM_32BIT -> PcmConvert.pcm32ToPacked24(pcm)
        else -> ByteArray(0)
    }
}
