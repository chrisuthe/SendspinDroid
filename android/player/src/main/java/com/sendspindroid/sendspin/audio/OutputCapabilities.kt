package com.sendspindroid.sendspin.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build

/** Which sample rates the current output takes, for hi-res playback. */
object OutputCapabilities {

    private val HI_RES_RATES = setOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
    private const val FALLBACK_RATE = 48_000

    /** [deviceRates] that are hi-res rates and that [accepts] takes; 48 kHz when there are none. */
    fun hiResRates(deviceRates: IntArray, accepts: (Int) -> Boolean): List<Int> =
        deviceRates.filter { it in HI_RES_RATES && accepts(it) }.ifEmpty { listOf(FALLBACK_RATE) }

    /**
     * The rates of the HDMI output. Only HDMI has been seen to reach the
     * receiver unchanged: Android's mixer resamples the other outputs, so
     * without HDMI this is 48 kHz alone.
     */
    fun hiResRates(context: Context): List<Int> {
        val audio = context.getSystemService(AudioManager::class.java) ?: return listOf(FALLBACK_RATE)
        val hdmi = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_HDMI ||
                it.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                it.type == AudioDeviceInfo.TYPE_HDMI_EARC
        }
        return hiResRates(hdmi?.sampleRates ?: intArrayOf(), ::playsDirect)
    }

    private fun playsDirect(sampleRate: Int): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        @Suppress("DEPRECATION")
        return AudioTrack.isDirectPlaybackSupported(format, attributes)
    }
}
