package io.github.gcbond.openhc.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVersionTest {

    @Test
    fun parseAcceptsTagAndSuffixedVersionNames() {
        assertEquals(listOf(1, 0, 3), UpdateVersion.parse("v1.0.3"))
        assertEquals(listOf(1, 0, 3), UpdateVersion.parse("1.0.3"))
        assertEquals(listOf(1, 0, 3), UpdateVersion.parse("1.0.3-dev"))
        assertEquals(listOf(2, 1), UpdateVersion.parse("V2.1"))
        assertEquals(listOf(1, 0, 3), UpdateVersion.parse("v1.0.3-beta.1"))
        assertEquals(listOf(1, 0, 3), UpdateVersion.parse("  1.0.3  "))
    }

    @Test
    fun parseRejectsUnrecognizedText() {
        assertNull(UpdateVersion.parse(null))
        assertNull(UpdateVersion.parse(""))
        assertNull(UpdateVersion.parse("最新版"))
        assertNull(UpdateVersion.parse("v1..2"))
        assertNull(UpdateVersion.parse("v1.0.3.4.5"))
    }

    @Test
    fun compareTreatsMissingSegmentsAsZero() {
        assertEquals(0, UpdateVersion.compare(listOf(1, 0), listOf(1, 0, 0)))
        assertTrue(UpdateVersion.compare(listOf(1, 0, 3), listOf(1, 0, 2)) > 0)
        assertTrue(UpdateVersion.compare(listOf(1, 0, 2), listOf(1, 0, 10)) < 0)
        assertTrue(UpdateVersion.compare(listOf(1, 0, 3, 1), listOf(1, 0, 3)) > 0)
    }

    @Test
    fun isNewerComparesRemoteTagAgainstCurrentVersion() {
        assertTrue(UpdateVersion.isNewer("v1.0.3", "1.0.2"))
        assertTrue(UpdateVersion.isNewer("v1.0.10", "1.0.9"))
        assertFalse(UpdateVersion.isNewer("v1.0.2", "1.0.2"))
        assertFalse(UpdateVersion.isNewer("v1.0.2", "1.0.2-dev"))
        assertFalse(UpdateVersion.isNewer("v1.0.1", "1.0.2"))
        assertFalse(UpdateVersion.isNewer("trunk", "1.0.2"))
        assertFalse(UpdateVersion.isNewer("v1.0.3", "not-a-version"))
    }

    @Test
    fun mirrorUsesPrefixAndIsIdempotent() {
        val raw = "https://github.com/hollisafk/CarHub/releases/download/v1.0.3/CarHub-v1.0.3.apk"
        val mirrored = UpdateConfig.mirror(raw)
        assertEquals("https://gh-proxy.com/$raw", mirrored)
        assertEquals(mirrored, UpdateConfig.mirror(mirrored))
        assertEquals(listOf(raw, mirrored), UpdateConfig.downloadUrls(raw))
    }
}
