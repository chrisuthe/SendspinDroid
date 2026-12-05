package com.sendspindroid.sendspin.protocol.message

/** Names and `device_info` strings "MUST be at most 64 bytes in UTF-8" (messaging.md). */
const val MAX_NAME_UTF8_BYTES = 64

/**
 * This string cut to at most [maxBytes] bytes of UTF-8, on a code point
 * boundary: a character that does not fit is left out whole, never split.
 */
fun String.truncateUtf8(maxBytes: Int): String {
    var bytes = 0
    var end = 0
    while (end < length) {
        val c = this[end]
        val pair = c.isHighSurrogate() && end + 1 < length && this[end + 1].isLowSurrogate()
        val size = when {
            pair -> 4
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            else -> 3
        }
        if (bytes + size > maxBytes) break
        bytes += size
        end += if (pair) 2 else 1
    }
    return substring(0, end)
}
