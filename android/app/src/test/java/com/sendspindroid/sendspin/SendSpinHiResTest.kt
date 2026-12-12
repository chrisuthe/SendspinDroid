package com.sendspindroid.sendspin

import com.sendspindroid.UserSettings
import com.sendspindroid.e2e.E2ETestBase
import com.sendspindroid.sendspin.decoder.AudioDecoderFactory
import com.sendspindroid.sendspin.protocol.message.MessageBuilder
import io.mockk.every
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the client advertises, and may ask for, with Hi-res audio on. */
class SendSpinHiResTest : E2ETestBase() {

    override fun configureUserSettings() {
        every { UserSettings.hiResAudio } returns true
        every { UserSettings.hiResSampleRates() } returns listOf(48_000, 192_000)
        every { UserSettings.getPreferredCodec() } returns "opus"
    }

    private fun supportedFormats(): List<MessageBuilder.FormatEntry> {
        every { AudioDecoderFactory.flacSupportsFloatOutput() } returns true
        val method = SendSpin::class.java.getDeclaredMethod("getSupportedFormats").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return method.invoke(client) as List<MessageBuilder.FormatEntry>
    }

    @Test
    fun `hi-res advertises the output's rates and no opus`() {
        val formats = supportedFormats()

        assertFalse(formats.any { it.codec == "opus" })
        assertTrue(formats.any { it.codec == "flac" && it.sampleRate == 192_000 && it.bitDepth == 24 })
    }

    @Test
    fun `a codec change does not pin a format on a hi-res connection`() {
        every { AudioDecoderFactory.flacSupportsFloatOutput() } returns true
        connectAndHandshake()

        client.setPreferredCodec("pcm")

        assertNull(getField<Any?>(client, "preferredFormat", SendSpin::class.java.superclass))
    }

    @Test
    fun `low memory mode wins over hi-res`() {
        every { UserSettings.lowMemoryMode } returns true

        val formats = supportedFormats()

        assertEquals(setOf(48_000), formats.map { it.sampleRate }.toSet())
        assertEquals(setOf(16), formats.map { it.bitDepth }.toSet())
    }
}
