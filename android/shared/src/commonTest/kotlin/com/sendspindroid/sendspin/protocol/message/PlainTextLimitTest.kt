package com.sendspindroid.sendspin.protocol.message

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Names and `device_info` strings "MUST be at most 64 bytes in UTF-8"
 * (rc2 messaging.md, `client/hello`). A cut must not split a character.
 */
class PlainTextLimitTest {

    private fun bytes(s: String) = s.encodeToByteArray().size

    @Test
    fun aStringWithinTheLimitIsUnchanged() {
        assertEquals("Kitchen Tablet", "Kitchen Tablet".truncateUtf8(64))
    }

    @Test
    fun twoByteCharactersAreCutWhole() {
        assertEquals("é".repeat(32), "é".repeat(40).truncateUtf8(64))
    }

    @Test
    fun aCharacterOutsideTheBmpIsNotSplit() {
        val grin = "😀" // four bytes in UTF-8, two UTF-16 units
        val cut = ("a" + grin.repeat(16)).truncateUtf8(64)
        assertEquals("a" + grin.repeat(15), cut)
        assertEquals(61, bytes(cut))
    }
}
