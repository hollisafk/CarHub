package com.lynkco.carlink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IccoaBoundarySimulationTest {

    @Test
    fun rtpPacketLossAndReorderMaintainsWaitingForIdrUntilSpsPpsIdr() {
        val logs = ArrayList<String>()
        val sink = WfdStreamSink(
            channelId = 1,
            rtspPort = 7236,
            rtpPort = 15550,
            onLog = { logs += it },
            onStreamState = {},
        )

        fun createRtpPacket(seq: Int, marker: Boolean, payload: ByteArray): ByteArray {
            // V=2, P=1 (padding 4B), X=1 (extension 4B), CC=0 => 0xB0; M, PT=33 => 0x21 or 0xA1
            val extLen = 4 // 1 word = 4 bytes
            val padLen = 4
            val fixedHdrLen = 12
            val total = fixedHdrLen + 4 + extLen + payload.size + padLen
            val pkt = ByteArray(total)
            pkt[0] = 0xB0.toByte()
            pkt[1] = ((if (marker) 0x80 else 0x00) or 33).toByte()
            pkt[2] = ((seq ushr 8) and 0xFF).toByte()
            pkt[3] = (seq and 0xFF).toByte()
            // Extension header
            pkt[12] = 0x12.toByte()
            pkt[13] = 0x34.toByte()
            pkt[14] = 0x00
            pkt[15] = 0x01
            // Payload
            System.arraycopy(payload, 0, pkt, fixedHdrLen + 4 + extLen, payload.size)
            // Padding length at last byte
            pkt[total - 1] = padLen.toByte()
            return pkt
        }

        fun buildTsPacket(pid: Int, cc: Int, pusi: Boolean, payload: ByteArray): ByteArray {
            val ts = ByteArray(188) { 0xFF.toByte() }
            ts[0] = 0x47
            ts[1] = (((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))).toByte()
            ts[2] = (pid and 0xFF).toByte()
            ts[3] = (0x10 or (cc and 0x0F)).toByte()
            val copyLen = minOf(payload.size, 184)
            System.arraycopy(payload, 0, ts, 4, copyLen)
            return ts
        }

        val idrPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, // SPS
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(), // PPS
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00, // IDR
        )
        val pPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22, // P-frame
        )

        // 1. Packet 1: seq=100 (IDR)
        val pkt1 = createRtpPacket(100, false, buildTsPacket(0x1011, 0, true, idrPes))
        sink.processRtpPacket(pkt1, pkt1.size, 1, "UDP")

        // 2. Drop Packet 2 (seq=101) - Simulated packet loss!
        // 3. Packet 3: seq=102 (P-frame) -> gap detected (delta=2)
        val pkt3 = createRtpPacket(102, false, buildTsPacket(0x1011, 2, true, pPes))
        sink.processRtpPacket(pkt3, pkt3.size, 2, "UDP")

        // Assert gap was detected via MPEG-TS CC and waitingForIdr is true
        assertTrue("Log should contain discontinuity", logs.any { it.contains("Stream discontinuity") && it.contains("TS CC") })
        assertTrue("Sink must remain waitingForIdr", sink.isWaitingForIdr())

        // Feeding P-frame must be dropped while waitingForIdr
        val rawP = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22)
        assertFalse("P-frame must be dropped", sink.dispatchReadyVideoFrame(rawP))
        assertTrue(sink.isWaitingForIdr())

        // Feed genuine IDR -> unlocks sink
        val spsPpsIdr = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00,
        )
        assertTrue("SPS/PPS/IDR must be accepted", sink.dispatchReadyVideoFrame(spsPpsIdr))
        assertFalse("Waiting for IDR must be cleared", sink.isWaitingForIdr())

        // Subsequent P-frame is accepted
        assertTrue("Subsequent P-frame accepted", sink.dispatchReadyVideoFrame(rawP))
    }

    @Test
    fun idleTimeoutDistinguishesShortPauseFromLongSilence() {
        val sink = WfdStreamSink(
            channelId = 1,
            rtspPort = 7236,
            rtpPort = 15550,
            onLog = {},
            onStreamState = {},
        )

        // NAL slice (non-IDR slice type 1)
        val halfSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte())
        val remainingSlice = byteArrayOf(0x11, 0x22, 0x33, 0x44)

        // 1. Send half slice at t = 1000ms
        sink.feedPartialPesBytesForTest(halfSlice, 1000L)

        // 2. Pause 60ms (t = 1060ms): greater than old 45ms jitter, but less than 180ms threshold
        val flushedAt60 = sink.checkAndFlushIdlePesFrameForTest(1060L)
        assertNull("Short 60ms pause must NOT prematurely flush incomplete slice", flushedAt60)

        // 3. Complete the slice at t = 1060ms
        sink.feedPartialPesBytesForTest(remainingSlice, 1060L)

        // 4. Check at t = 1200ms (140ms idle): still < 180ms
        val flushedAt140 = sink.checkAndFlushIdlePesFrameForTest(1200L)
        assertNull("Pause < 180ms must not flush", flushedAt140)

        // 5. Check at t = 1240ms (180ms idle): silence >= 180ms triggers quiet frame flush
        val flushedAt180 = sink.checkAndFlushIdlePesFrameForTest(1240L)
        assertNotNull("Silence >= 180ms must flush full frame", flushedAt180)
        assertEquals(halfSlice.size + remainingSlice.size, flushedAt180!!.size)
    }

    @Test
    fun audioFormatAutoRoutingAacVsPcm() {
        val logs = ArrayList<String>()
        val player = IccoaAudioPlayer(onLog = { logs += it })

        // ADTS AAC frame: 7 bytes header, syncword = 0xFFF, layer = 00, frameLen = 7
        val adtsAac = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(), 0x50.toByte(), 0x80.toByte(),
            0x00.toByte(), 0xFF.toByte(), 0xFC.toByte(),
        )

        // Raw LPCM audio (WFD stereo 16-bit PCM)
        val rawPcm = byteArrayOf(
            0x00, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70.toByte(),
            0x80.toByte(), 0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
        )

        // Header signature verification
        assertTrue("ADTS AAC header must be identified as AAC", IccoaAudioPlayer.isAdtsFrame(adtsAac))
        assertFalse("Raw PCM must NOT be identified as AAC", IccoaAudioPlayer.isAdtsFrame(rawPcm))

        // Feed ADTS AAC into audio stream
        player.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, adtsAac)
        assertEquals(IccoaAudioPlayer.MIME_AAC, player.getStreamMime(IccoaAudioPlayer.STREAM_CAST_MUSIC))

        // Feed raw PCM -> confirms MIME recognition routes WFD LPCM to PCM AudioTrack without misclassifying as AAC
        player.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, rawPcm)
        assertEquals(IccoaAudioPlayer.MIME_PCM, player.getStreamMime(IccoaAudioPlayer.STREAM_CAST_MUSIC))
    }
}
