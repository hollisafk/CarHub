package io.github.gcbond.openhc.core.common

import org.junit.Assert.assertEquals
import org.junit.Test

class HexTest {
    @Test
    fun allBytesRoundTripLowerCaseAndUpperCase() {
        val all = ByteArray(256) { it.toByte() }
        val expectedLower = (0..255).joinToString("") { "%02x".format(it) }
        val expectedUpper = (0..255).joinToString("") { "%02X".format(it) }
        assertEquals(expectedLower, all.toHex())
        assertEquals(expectedUpper, all.toHex(upperCase = true))
        assertEquals(all.asList(), expectedLower.hexToBytes().toList())
        assertEquals(all.asList(), expectedUpper.hexToBytes().toList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun oddLengthRejected() {
        "abc".hexToBytes()
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonHexCharRejected() {
        "0g".hexToBytes()
    }
}
