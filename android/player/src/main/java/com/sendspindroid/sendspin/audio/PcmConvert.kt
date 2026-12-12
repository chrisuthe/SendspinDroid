package com.sendspindroid.sendspin.audio

import android.media.AudioFormat
import kotlin.math.roundToInt

/**
 * The AudioTrack encoding that plays PCM of [bitDepth] on API level [sdk], or
 * null when it cannot be played. Integer 24 and 32 bit need API 31. Below it,
 * 24 bit goes out as float, whose 24 bit mantissa holds every sample exactly;
 * 32 bit integers do not fit in a float, so they are refused.
 */
fun trackEncodingFor(bitDepth: Int, sdk: Int): Int? = when (bitDepth) {
    16 -> AudioFormat.ENCODING_PCM_16BIT
    24 -> if (sdk >= 31) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_FLOAT
    32 -> if (sdk >= 31) AudioFormat.ENCODING_PCM_32BIT else null
    else -> null
}

/** Conversions between little-endian PCM sample formats. */
object PcmConvert {

    private const val SCALE_24 = 8_388_608f // 2^23
    private const val MAX_24 = 8_388_607
    private const val MIN_24 = -8_388_608

    /** Converts [size] bytes of packed 24 bit PCM to floats in [dst]; returns the sample count. */
    fun packed24ToFloat(src: ByteArray, offset: Int, size: Int, dst: FloatArray): Int {
        val samples = size / 3
        var p = offset
        for (i in 0 until samples) {
            // The top byte keeps its sign
            val value = (src[p].toInt() and 0xFF) or
                ((src[p + 1].toInt() and 0xFF) shl 8) or
                (src[p + 2].toInt() shl 16)
            dst[i] = value / SCALE_24
            p += 3
        }
        return samples
    }

    /** Converts little-endian float PCM to packed 24 bit, clamping what is out of range. */
    fun floatLeToPacked24(src: ByteArray): ByteArray {
        val samples = src.size / 4
        val out = ByteArray(samples * 3)
        for (i in 0 until samples) {
            val p = i * 4
            val bits = (src[p].toInt() and 0xFF) or
                ((src[p + 1].toInt() and 0xFF) shl 8) or
                ((src[p + 2].toInt() and 0xFF) shl 16) or
                (src[p + 3].toInt() shl 24)
            val value = (Float.fromBits(bits) * SCALE_24).roundToInt().coerceIn(MIN_24, MAX_24)
            out[i * 3] = value.toByte()
            out[i * 3 + 1] = (value shr 8).toByte()
            out[i * 3 + 2] = (value shr 16).toByte()
        }
        return out
    }

    /** Narrows 32 bit PCM to packed 24 bit: each sample loses its low byte. */
    fun pcm32ToPacked24(src: ByteArray): ByteArray {
        val samples = src.size / 4
        val out = ByteArray(samples * 3)
        for (i in 0 until samples) {
            src.copyInto(out, i * 3, i * 4 + 1, i * 4 + 4)
        }
        return out
    }

    /** Widens 16 bit PCM to packed 24 bit: each sample gets a zero low byte. */
    fun pcm16ToPacked24(src: ByteArray): ByteArray {
        val samples = src.size / 2
        val out = ByteArray(samples * 3)
        for (i in 0 until samples) {
            out[i * 3 + 1] = src[i * 2]
            out[i * 3 + 2] = src[i * 2 + 1]
        }
        return out
    }
}
