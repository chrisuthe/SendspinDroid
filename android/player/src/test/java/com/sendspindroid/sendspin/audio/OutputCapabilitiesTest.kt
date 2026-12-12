package com.sendspindroid.sendspin.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class OutputCapabilitiesTest {

    @Test
    fun `only known rates the output takes`() {
        assertEquals(
            listOf(44100, 96000),
            OutputCapabilities.hiResRates(intArrayOf(32000, 44100, 96000, 192000)) { it != 192000 },
        )
    }

    @Test
    fun `no reported rates means 48k`() {
        assertEquals(listOf(48000), OutputCapabilities.hiResRates(intArrayOf()) { true })
    }
}
