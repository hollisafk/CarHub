package com.lynkco.carlink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IccoaProtocolTest {

    @Test
    fun frameHeaderRoundTripAndCrc16() {
        val payload = "iccoa-2.0-dual-stream".toByteArray(Charsets.UTF_8)
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.START_NEW_CAST_CHANNEL_REQUEST,
            messageType = MessageType.REQ,
            payload = payload,
            seqId = 42,
        )
        val encoded = frame.encode()
        assertEquals(IccoaFrame.HEADER_SIZE + payload.size, encoded.size)

        val decoded = IccoaFrame.decode(encoded)
        assertEquals(42, decoded.seqId)
        assertEquals(SourceDevice.CAR, decoded.source)
        assertEquals(DataFormat.PB3, decoded.format)
        assertEquals(MessageType.REQ, decoded.messageType)
        assertEquals(CmdCategory.CONTROL, decoded.category)
        assertEquals(55, decoded.methodIndex)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun cryptoEcdhEcdsaHkdfAesGcm() {
        val carAuth = IccoaCrypto.generateEcKeyPair()
        val carAg = IccoaCrypto.generateEcKeyPair()
        val phoneAg = IccoaCrypto.generateEcKeyPair()

        val carAgRaw = IccoaCrypto.encodeRawPublicKey(carAg.public)
        val phoneAgRaw = IccoaCrypto.encodeRawPublicKey(phoneAg.public)
        assertEquals(64, carAgRaw.size)
        assertEquals(64, phoneAgRaw.size)

        val sig = IccoaCrypto.signEcdsa(carAuth.private, carAgRaw)
        assertTrue(IccoaCrypto.verifyEcdsa(carAuth.public, carAgRaw, sig))

        val secretCar = IccoaCrypto.ecdhSharedSecret(carAg.private, IccoaCrypto.decodeRawPublicKey(phoneAgRaw))
        val secretPhone = IccoaCrypto.ecdhSharedSecret(phoneAg.private, IccoaCrypto.decodeRawPublicKey(carAgRaw))
        assertArrayEquals(secretCar, secretPhone)

        val nonce = IccoaCrypto.randomBytes(32)
        val keyCar = IccoaCrypto.deriveSessionKey(secretCar, nonce)
        val keyPhone = IccoaCrypto.deriveSessionKey(secretPhone, nonce)
        assertEquals(16, keyCar.size)
        assertArrayEquals(keyCar, keyPhone)

        val plaintext = "192.168.43.100".toByteArray(Charsets.UTF_8)
        val ct = IccoaCrypto.encryptAesGcm(keyCar, plaintext)
        val pt = IccoaCrypto.decryptAesGcm(keyPhone, ct)
        assertArrayEquals(plaintext, pt)

        // Empty plaintext (0B -> 16B GCM tag, 36B UCar wire payload) must round-trip cleanly
        val emptyUCar = IccoaCrypto.encryptUCarPayload(keyCar, ByteArray(0))
        assertEquals(36, emptyUCar.size)
        assertArrayEquals(ByteArray(0), IccoaCrypto.decryptUCarPayload(keyPhone, emptyUCar))
    }

    @Test
    fun proto20DualStreamCodecs() {
        val req = IccoaProto.encodeStartNewCastChannelRequest(IccoaProto.Ports.RTSP_SECONDARY_CLUSTER)
        assertEquals(7246, IccoaProto.decodeStartNewCastChannelResponse(req))

        val invoke = IccoaProto.encodeInvokeApp(
            appId = 7,
            packageName = "com.autonavi.minimap",
            displayWidth = 1920,
            displayHeight = 720,
            castChannelId = 2,
        )
        val fields = ProtoWire.readFields(invoke)
        assertEquals(2L, fields.first { it.number == 6 }.varint)
        assertEquals("com.autonavi.minimap", fields.first { it.number == 2 }.bytes.toString(Charsets.UTF_8))

        val cfgBytes = IccoaProto.encodeGetUCarConfigResponse(
            IccoaProto.CarConfigSpec(
                carBrMac = byteArrayOf(1, 2, 3, 4, 5, 6),
                screenWidth = 1920,
                screenHeight = 1080,
                dpi = 240,
                videoWidth = 1920,
                videoHeight = 1080,
                fps = 60,
                supportP2p = true,
                supportSoftAp = true,
                defaultChannel = 6,
            ),
        )
        val workModes = ProtoWire.readFields(cfgBytes).first { it.number == 18 }.varint.toInt()
        assertTrue((workModes and IccoaProto.WorkModes.NORMAL_CAST) != 0)
    }

    @Test
    fun protoWireRejectsMalformedNegativeOrOversizedLength() {
        // Field 1, WIRE_LEN (tag = 0x0A), length = -1 encoded as 10-byte varint -> must not throw
        val badNeg = byteArrayOf(
            0x0A,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01,
        )
        assertTrue(ProtoWire.readFields(badNeg).isEmpty())

        // Field 1, WIRE_LEN, length = 100 when only 2 bytes remain -> must stop cleanly
        val truncated = byteArrayOf(0x0A, 100, 0x41, 0x42)
        assertTrue(ProtoWire.readFields(truncated).isEmpty())
    }

    @Test
    fun wfdRtspClusterSinkResponder() {
        val sink = WfdStreamSink(
            channelId = 2,
            rtspPort = 7246,
            rtpPort = 15560,
            onLog = {},
            onStreamState = {},
        )
        val resp = sink.buildRtspResponse(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            "3",
            "wfd_video_formats\r\nwfd_client_rtp_ports\r\n",
        )
        assertTrue(resp.contains("RTSP/1.0 200 OK"))
        assertTrue(resp.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 15560 0 mode=play"))
    }

    @Test
    fun wfdRtpHeaderParsingHandlesExtensionAndPadding() {
        val sink = WfdStreamSink(channelId = 1, rtspPort = 7236, rtpPort = 15550, onLog = {}, onStreamState = {})
        // V=2, P=1, X=1, CC=0 => 0xB0; M=1, PT=33 => 0xA1; seq=0x1234
        // 12B fixed header + 4B ext header + 4B ext data (1 word) + 4B payload + 2B padding = 26B
        val pkt = ByteArray(26)
        pkt[0] = 0xB0.toByte()
        pkt[1] = 0xA1.toByte()
        pkt[2] = 0x12
        pkt[3] = 0x34
        // Extension header: profile=0xABCD, length=1 (1x32-bit word = 4 bytes)
        pkt[12] = 0xAB.toByte()
        pkt[13] = 0xCD.toByte()
        pkt[14] = 0x00
        pkt[15] = 0x01
        // Payload at offset 20..23
        pkt[20] = 0x47
        // Padding length at last byte = 2
        pkt[25] = 0x02

        val info = sink.parseRtpHeader(pkt, pkt.size)
        assertNotNull(info)
        assertEquals(33, info!!.payloadType)
        assertTrue(info.marker)
        assertEquals(0x1234, info.sequenceNumber)
        assertEquals(20, info.payloadOffset)
        assertEquals(4, info.payloadLength)

        // Invalid RTP version (V=1) should return null
        val badVer = pkt.copyOf()
        badVer[0] = 0x40
        assertNull(sink.parseRtpHeader(badVer, badVer.size))
    }

    @Test
    fun wfdStrictIdrGatingNeverFeedsUnreferencedPFrames() {
        val sink = WfdStreamSink(channelId = 1, rtspPort = 7236, rtpPort = 15550, onLog = {}, onStreamState = {})
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22)
        val spsPpsIdr = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, // SPS (type 7)
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(), // PPS (type 8)
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00, // IDR (type 5)
        )

        // Even after 40 P-frames, sink must NOT release waitingForIdr without a genuine IDR
        repeat(40) {
            assertFalse("P-frame #$it must be dropped while waitingForIdr", sink.dispatchReadyVideoFrame(pFrame))
        }
        // Genuine IDR unlocks playback
        assertTrue(sink.dispatchReadyVideoFrame(spsPpsIdr))
        // Subsequent P-frames are accepted
        assertTrue(sink.dispatchReadyVideoFrame(pFrame))
    }

    @Test
    fun wfdTsDiscontinuityDiscardsBrokenFrameAndWaitsForIdr() {
        val logs = ArrayList<String>()
        val sink = WfdStreamSink(
            channelId = 1,
            rtspPort = 7236,
            rtpPort = 15550,
            onLog = { logs += it },
            onStreamState = {},
        )

        fun buildTsPacket(pid: Int, cc: Int, pusi: Boolean, payload: ByteArray): ByteArray {
            val ts = ByteArray(188) { 0xFF.toByte() }
            ts[0] = 0x47
            ts[1] = (((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))).toByte()
            ts[2] = (pid and 0xFF).toByte()
            ts[3] = (0x10 or (cc and 0x0F)).toByte() // payload only (afc=1)
            val copyLen = minOf(payload.size, 184)
            System.arraycopy(payload, 0, ts, 4, copyLen)
            return ts
        }

        // PES header (9 bytes, pesHeaderDataLen=0) + SPS/PPS/IDR
        val idrPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00,
        )
        val pPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22,
        )

        // Feed IDR (cc=0), then P-frame (cc=1) to flush IDR
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 0, true, idrPes), 0, 188)
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 1, true, pPes), 0, 188)
        // Simulate packet loss: jump cc=1 -> cc=4 (non-PUSI tail)
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 4, false, byteArrayOf(0x11, 0x22, 0x33)), 0, 188)

        assertTrue(logs.any { it.contains("Stream discontinuity") })
        // After discontinuity, a P-frame must be rejected until a fresh IDR arrives
        val rawP = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22)
        assertFalse(sink.dispatchReadyVideoFrame(rawP))
    }

    @Test
    fun wifiTransportWireConnectTypeAndSanitizeMac() {
        assertEquals(Wifi24gTransport.WIRE_TYPE_P2P, Wifi24gTransport.resolveWireConnectType(1))
        assertEquals(Wifi24gTransport.WIRE_TYPE_SOFTAP, Wifi24gTransport.resolveWireConnectType(2))
        assertEquals(1002, Wifi24gTransport.resolveWireConnectType(2))
        assertEquals("28:0f:eb:47:3c:5a", Wifi24gTransport.sanitizeMac("28:0f:ffffffeb:47:3c:5a"))
    }

    @Test
    fun uibcMapTouchToSourceHandlesAllRotations() {
        // rot=0: identity
        assertEquals(270 to 238, UibcInputClient.mapTouchToSource(0.25f, 0.5f, 1080, 476, 0))
        // rot=3 (+90° CW portrait mirror 1080x476): upright top-left (0,0) -> (0, 475); top-right (1,0) -> (0, 0)
        assertEquals(0 to 475, UibcInputClient.mapTouchToSource(0f, 0f, 1080, 476, 3))
        assertEquals(0 to 0, UibcInputClient.mapTouchToSource(1f, 0f, 1080, 476, 3))
        assertEquals(1079 to 475, UibcInputClient.mapTouchToSource(0f, 1f, 1080, 476, 3))
        // rot=1 (-90° CCW): upright top-left (0,0) -> (1079, 0)
        assertEquals(1079 to 0, UibcInputClient.mapTouchToSource(0f, 0f, 1080, 476, 1))
        // rot=2 (180°): upright top-left (0,0) -> (1079, 475)
        assertEquals(1079 to 475, UibcInputClient.mapTouchToSource(0f, 0f, 1080, 476, 2))
    }

    @Test
    fun wfdClusterLowBandwidthAndBetweenFrameCcLossGatesOnIdr() {
        val sink = WfdStreamSink(
            channelId = 2,
            rtspPort = 7246,
            rtpPort = 15560,
            displayDpi = 160,
            lowBandwidthClusterProvider = { true },
            onLog = {},
            onStreamState = {},
        )
        val resp = sink.buildRtspResponse(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            "3",
            "wfd_video_formats\r\nwfd_car_display_mode\r\n",
        )
        assertTrue(resp.contains("display=1280:480;dpi=160;fps=60"))

        fun buildTsPacket(pid: Int, cc: Int, pusi: Boolean, payload: ByteArray): ByteArray {
            val ts = ByteArray(188) { 0xFF.toByte() }
            ts[0] = 0x47
            ts[1] = (((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))).toByte()
            ts[2] = (pid and 0xFF).toByte()
            ts[3] = (0x10 or (cc and 0x0F)).toByte()
            System.arraycopy(payload, 0, ts, 4, minOf(payload.size, 184))
            return ts
        }

        val idrPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00,
        )
        val pPes = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22,
        )
        // Acquire IDR cleanly
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 0, true, idrPes), 0, 188)
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 1, true, pPes), 0, 188)
        assertFalse(sink.isWaitingForIdr())

        // Flush P-frame cleanly (pesFrameBuf becomes empty), then jump CC 1 -> 5 (entire P-frame dropped)
        sink.checkAndFlushIdlePesFrameForTest(System.currentTimeMillis() + 500L)
        sink.extractMpegTsVideo(buildTsPacket(0x1011, 5, true, pPes), 0, 188)
        assertTrue("Between-frame TS CC loss must gate on next IDR to prevent P-frame mosaic", sink.isWaitingForIdr())
    }

    @Test
    fun authWorkModeNegotiationPreservesVivo20AndSelectsSingleModeForCompat10() {
        val vivoModes = IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT
        val compatCarModes = IccoaProto.WorkModes.NORMAL_CAST or
            IccoaProto.WorkModes.APP_FULLSCREEN_CAST or
            IccoaProto.WorkModes.APP_WINDOW_CAST

        // Vivo 2.0 default (protocolCompat10 = false) MUST keep full 0xB0D bitmask untouched
        assertEquals(
            vivoModes,
            IccoaSessionServer.selectAuthWorkMode(
                phoneWorkModes = 0xB0D,
                carWorkModes = vivoModes,
                protocolCompat10 = false,
            ),
        )

        // Xiaomi 17 Pro (phoneModes = 0x5 = NORMAL_CAST | APP_FULLSCREEN_CAST) in compat mode
        // MUST receive a single valid selected mode (NORMAL_CAST = 1), NOT bitmask 0xd
        assertEquals(
            IccoaProto.WorkModes.NORMAL_CAST,
            IccoaSessionServer.selectAuthWorkMode(
                phoneWorkModes = 0x5,
                carWorkModes = compatCarModes,
                protocolCompat10 = true,
            ),
        )

        // Phone advertising only APP_FULLSCREEN_CAST (0x4) in compat mode selects 0x4
        assertEquals(
            IccoaProto.WorkModes.APP_FULLSCREEN_CAST,
            IccoaSessionServer.selectAuthWorkMode(
                phoneWorkModes = 0x4,
                carWorkModes = compatCarModes,
                protocolCompat10 = true,
            ),
        )

        // Protocol version: compat mode pins 1281 (ICCOA 1.5) even when phone sends 1793 (1.7),
        // while Vivo 2.0 default preserves phone version echo
        assertEquals(1281, IccoaSessionServer.selectAuthProtocolVersion(1793, protocolCompat10 = true))
        assertEquals(1793, IccoaSessionServer.selectAuthProtocolVersion(1793, protocolCompat10 = false))

        // Wire-level GetUCarConfigResponse check for compat10 fields (14, 17, 18, 24)
        val compatCfg = IccoaProto.CarConfigSpec(
            carBrMac = byteArrayOf(0x28, 0x0F, 0xEB.toByte(), 0x02, 0x01, 0x81.toByte()),
            screenWidth = 1920,
            screenHeight = 1080,
            dpi = 240,
            videoWidth = 1920,
            videoHeight = 1080,
            fps = 60,
            supportP2p = false,
            supportSoftAp = true,
            defaultChannel = 149,
            sdkVersion = "v1.5.3-202312071948-d8ad20b",
            workModes = IccoaProto.WorkModes.NORMAL_CAST,
            supportLowLatencyDecodingMode = false,
            realDpi = 240,
        )
        val fields = ProtoWire.readFields(IccoaProto.encodeGetUCarConfigResponse(compatCfg)).associateBy { it.number }
        assertEquals(null, fields[14]) // proto3 false omitted
        assertEquals("v1.5.3-202312071948-d8ad20b", fields[17]!!.bytes.toString(Charsets.UTF_8))
        assertEquals(1L, fields[18]!!.varint)
        assertEquals(240L, fields[24]!!.varint)
    }

    @Test
    fun naviSnapshotMergePreservesTbtWhenEmptyNavTrueFollows() {
        val icon = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val fullTbt = com.lynkco.carlink.carlink.NaviSnapshot(
            navigating = true,
            directionIcon = icon,
            distance = "169",
            distanceUnit = "米",
            operation = "进入",
            where = "江浦中路",
            title1 = "剩余 5.2 公里",
            title2 = "预计 12 分钟",
            updatedAtMs = 1000L,
        )
        // Vivo follow-up status/ETA-only packet arriving 2ms later with empty TBT fields
        val emptyFollowUp = com.lynkco.carlink.carlink.NaviSnapshot(
            navigating = true,
            directionIcon = null,
            distance = "",
            distanceUnit = "",
            operation = "",
            where = "",
            title1 = "",
            title2 = "预计 11 分钟",
            updatedAtMs = 1002L,
        )
        val merged = fullTbt.mergeWith(emptyFollowUp)
        assertTrue(merged.navigating)
        assertEquals("169", merged.distance)
        assertEquals("米", merged.distanceUnit)
        assertEquals("进入", merged.operation)
        assertEquals("江浦中路", merged.where)
        assertArrayEquals(icon, merged.directionIcon)
        assertEquals("剩余 5.2 公里", merged.title1)
        assertEquals("预计 11 分钟", merged.title2)

        // When navigation genuinely ends (nav=false), stale TBT must be cleared
        val ended = merged.mergeWith(com.lynkco.carlink.carlink.NaviSnapshot(navigating = false, updatedAtMs = 2000L))
        assertFalse(ended.navigating)
        assertEquals("", ended.distance)
        assertEquals("", ended.where)
    }

    @Test
    fun wifiSoftApMacSelectionNeverLeaksWlan0WhenDedicatedSoftApOrLocalOnlyHotspotActive() {
        val swlanWithMac = listOf(
            Wifi24gTransport.NetIfaceMac("wlan0", true, "aa:bb:cc:dd:ee:01"),
            Wifi24gTransport.NetIfaceMac("swlan0", true, "aa:bb:cc:dd:ee:02"),
        )
        assertEquals(
            "aa:bb:cc:dd:ee:02",
            Wifi24gTransport.selectInterfaceMac(swlanWithMac, preferSoftAp = true, localOnlyHotspotBssid = null, localOnlyHotspotActive = true),
        )

        // Android 12+ hides swlan0 MAC -> MUST return null (wildcard 02:00:00:00:00:00), NOT wlan0 STA MAC
        val swlanHidden = listOf(
            Wifi24gTransport.NetIfaceMac("wlan0", true, "aa:bb:cc:dd:ee:01"),
            Wifi24gTransport.NetIfaceMac("swlan0", true, null),
        )
        assertNull(
            Wifi24gTransport.selectInterfaceMac(swlanHidden, preferSoftAp = true, localOnlyHotspotBssid = null, localOnlyHotspotActive = false),
        )

        // Active LocalOnlyHotspot without exposed BSSID -> MUST return null rather than leaking wlan0
        val onlyWlan = listOf(
            Wifi24gTransport.NetIfaceMac("wlan0", true, "aa:bb:cc:dd:ee:01"),
        )
        assertNull(
            Wifi24gTransport.selectInterfaceMac(onlyWlan, preferSoftAp = true, localOnlyHotspotBssid = null, localOnlyHotspotActive = true),
        )

        // Explicit SoftApConfiguration BSSID wins immediately
        assertEquals(
            "12:34:56:78:9a:bc",
            Wifi24gTransport.selectInterfaceMac(onlyWlan, preferSoftAp = true, localOnlyHotspotBssid = "12:34:56:78:9A:BC", localOnlyHotspotActive = true),
        )

        // Single-interface head unit (e.g. 820A running system SoftAP on wlan0) keeps wlan0 MAC
        assertEquals(
            "aa:bb:cc:dd:ee:01",
            Wifi24gTransport.selectInterfaceMac(onlyWlan, preferSoftAp = true, localOnlyHotspotBssid = null, localOnlyHotspotActive = false),
        )
    }

    @Test
    fun xiaomiTcpRtpSelectionAndRtspResponse() {
        assertTrue(com.lynkco.carlink.carlink.CarLinkManager.shouldUseTcpRtp("Xiaomi", "M2012K11AC"))
        assertTrue(com.lynkco.carlink.carlink.CarLinkManager.shouldUseTcpRtp("", "Redmi K40"))
        assertTrue(com.lynkco.carlink.carlink.CarLinkManager.shouldUseTcpRtp("", "", "POCO F5"))
        assertFalse(com.lynkco.carlink.carlink.CarLinkManager.shouldUseTcpRtp("vivo", "V2324A", "vivo X100"))
        assertFalse(com.lynkco.carlink.carlink.CarLinkManager.shouldUseTcpRtp("OPPO", "CPH2551", "Find X7"))

        val tcpSink = WfdStreamSink(
            channelId = 1,
            rtspPort = 7236,
            rtpPort = 15550,
            useTcpRtpProvider = { true },
            onLog = {},
            onStreamState = {},
        )
        val resp = tcpSink.buildRtspResponse(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            "3",
            "wfd_client_rtp_ports\r\n",
        )
        assertTrue(resp.contains("wfd_client_rtp_ports: RTP/AVP/TCP;unicast 15550 0 mode=play"))
    }

    @Test
    fun tcpRtpFrameReaderSurvivesTimeoutBetweenLengthHeaderBytes() {
        val payload = byteArrayOf(0x80.toByte(), 0x21, 0x00, 0x01, 0x47, 0x10, 0x11, 0x10, 0x01, 0x02, 0x03, 0x04, 0x05)
        // 2-byte big-endian length (13 = 0x00 0x0D) + payload, with SocketTimeoutException injected
        // before byte 0, between byte 0 and byte 1, and mid-payload.
        val wire = byteArrayOf(0x00, payload.size.toByte()) + payload
        var step = 0
        var pos = 0
        var idleTimeouts = 0
        val flakyStream = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                step++
                return when (step) {
                    1 -> throw java.net.SocketTimeoutException("idle before header")
                    2 -> { // deliver only byte 0 of length header
                        b[off] = wire[pos++]
                        1
                    }
                    3 -> throw java.net.SocketTimeoutException("split inside 2-byte header")
                    4 -> { // deliver byte 1 of length header
                        b[off] = wire[pos++]
                        1
                    }
                    5 -> { // deliver first 5 bytes of payload
                        val take = minOf(5, len)
                        System.arraycopy(wire, pos, b, off, take)
                        pos += take
                        take
                    }
                    6 -> throw java.net.SocketTimeoutException("mid-payload pause")
                    else -> {
                        if (pos >= wire.size) return -1
                        val take = minOf(wire.size - pos, len)
                        System.arraycopy(wire, pos, b, off, take)
                        pos += take
                        take
                    }
                }
            }
        }
        val lenHdr = ByteArray(2)
        val buf = ByteArray(256)
        val n = WfdStreamSink.readTcpRtpFrame(
            input = flakyStream,
            lenHdr = lenHdr,
            buf = buf,
            isRunning = { true },
            onIdleTimeout = { idleTimeouts++ },
        )
        assertEquals(payload.size, n)
        assertEquals(1, idleTimeouts) // only idle timeout before byte 0 triggers flush
        assertArrayEquals(payload, buf.copyOfRange(0, n))
    }

    @Test
    fun authQuickReconnectOnUnpairedHeadUnitRequestsNormalPairingRestart() {
        assertEquals(
            IccoaSessionServer.AUTH_RESULT_RESTART_NORMAL_PAIRING,
            IccoaSessionServer.selectAuthResultCode(isQuickReconnect = true, hasPairedPhone = false),
        )
        assertEquals(
            IccoaSessionServer.AUTH_RESULT_OK,
            IccoaSessionServer.selectAuthResultCode(isQuickReconnect = true, hasPairedPhone = true),
        )
        assertEquals(
            IccoaSessionServer.AUTH_RESULT_OK,
            IccoaSessionServer.selectAuthResultCode(isQuickReconnect = false, hasPairedPhone = false),
        )
    }

    @Test
    fun musicInfoDecodeAndIncrementalMerge() {
        val cover = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val raw = ProtoWire.Writer().apply {
            writeString(1, "Jay Chou")
            writeString(2, "Fantasy")
            writeString(4, "慢慢等")
            writeVarintField(5, 240_000L)
            writeString(6, "爱在西元前")
            writeInt32Force(10, 12_345)
            writeBool(11, true)
            writeBool(12, true)
            writeBytes(13, cover)
            writeInt32Force(14, 7)
            writeString(15, "media-1")
        }.toByteArray()

        val first = IccoaProto.decodeMusicInfo(raw)
        assertEquals("爱在西元前", first.title)
        assertEquals("Jay Chou", first.artist)
        assertEquals("Fantasy", first.album)
        assertEquals("慢慢等", first.lyrics)
        assertEquals(240_000L, first.durationMs)
        assertEquals(12_345, first.currentTimeMs)
        assertTrue(first.isFavorite)
        assertTrue(first.isPlaying)
        assertArrayEquals(cover, first.coverArt)
        assertEquals(7, first.appId)
        assertEquals("media-1", first.mediaId)

        // Progress-only tick preserves track metadata & cover art
        val tickRaw = ProtoWire.Writer().apply {
            writeInt32Force(10, 15_000)
            writeBool(12, true)
            writeString(15, "media-1")
        }.toByteArray()
        val merged = first.mergeWith(IccoaProto.decodeMusicInfo(tickRaw))
        assertEquals("爱在西元前", merged.title)
        assertEquals("Jay Chou", merged.artist)
        assertEquals(15_000, merged.currentTimeMs)
        assertArrayEquals(cover, merged.coverArt)

        // id = -1 indicates media session destroyed
        val cleared = merged.mergeWith(
            IccoaProto.decodeMusicInfo(
                ProtoWire.Writer().apply { writeInt32Force(14, -1) }.toByteArray(),
            ),
        )
        assertEquals("", cleared.title)
        assertFalse(cleared.isPlaying)
        assertEquals(null, cleared.coverArt)

        // Empty stopped frame (no title, no mediaId, not playing, pos=0) also clears stale track
        val emptyStop = merged.mergeWith(
            IccoaProto.decodeMusicInfo(ByteArray(0)),
        )
        assertEquals("", emptyStop.title)
        assertFalse(emptyStop.isPlaying)
        assertEquals(null, emptyStop.coverArt)
    }

    @Test
    fun backgroundAndPauseCastEncodingRespectsCompat10() {
        val bgFull = ProtoWire.readFields(
            IccoaProto.encodeNotifyCarToBackground(castChannelId = 7236, compat10 = false, timestampMs = 123456L),
        ).associateBy { it.number }
        assertEquals(123456L, bgFull[1]!!.varint)
        assertEquals(7236L, bgFull[2]!!.varint)

        val bgCompat = ProtoWire.readFields(
            IccoaProto.encodeNotifyCarToBackground(castChannelId = 7236, compat10 = true, timestampMs = 123456L),
        ).associateBy { it.number }
        assertEquals(123456L, bgCompat[1]!!.varint)
        assertEquals(null, bgCompat[2])

        val pauseFull = ProtoWire.readFields(
            IccoaProto.encodePauseCast(castChannelId = 7246, compat10 = false, timestampMs = 999L),
        ).associateBy { it.number }
        assertEquals(999L, pauseFull[1]!!.varint)
        assertEquals(7246L, pauseFull[2]!!.varint)
    }

    @Test
    fun sensorEncodersMatchUcarProtoFieldNumbersAndDoublePrecision() {
        val gpsBytes = IccoaProto.encodeSensorGps(
            altitude = 12.5,
            latitude = 31.2304,
            longitude = 121.4737,
            speedKmh = 68,
            headingDeg = 180,
            timestampMs = 55555L,
        )
        val gpsFields = ProtoWire.readFields(gpsBytes).associateBy { it.number }
        fun decodeDouble(bytes: ByteArray): Double {
            var bits = 0L
            for (i in 0 until 8) {
                bits = bits or ((bytes[i].toLong() and 0xFFL) shl (i * 8))
            }
            return java.lang.Double.longBitsToDouble(bits)
        }
        assertEquals(12.5, decodeDouble(gpsFields[1]!!.bytes), 1e-9)
        assertEquals(31.2304, decodeDouble(gpsFields[2]!!.bytes), 1e-9)
        assertEquals(121.4737, decodeDouble(gpsFields[3]!!.bytes), 1e-9)
        assertEquals(68L, gpsFields[6]!!.varint)
        assertEquals(180L, gpsFields[7]!!.varint)
        assertEquals(55555L, gpsFields[10]!!.varint)

        val gearFields = ProtoWire.readFields(
            IccoaProto.encodeSensorGearInfo(IccoaProto.GearState.DRIVE, speedKmh = 42),
        ).associateBy { it.number }
        assertEquals(IccoaProto.GearState.DRIVE.toLong(), gearFields[1]!!.varint)
        assertEquals(42L, gearFields[2]!!.varint)

        val lightsFields = ProtoWire.readFields(
            IccoaProto.encodeSensorLights(lowBeamOn = true, clearanceLampOn = true, backupLampOn = false),
        ).associateBy { it.number }
        assertEquals(1L, lightsFields[1]!!.varint)
        assertEquals(1L, lightsFields[3]!!.varint)
        assertEquals(null, lightsFields[4])

        val luxFields = ProtoWire.readFields(
            IccoaProto.encodeSensorLightInfo(currentLux = 15.0),
        ).associateBy { it.number }
        assertEquals(100000.0, decodeDouble(luxFields[1]!!.bytes), 1e-6)
        assertEquals(0.0, decodeDouble(luxFields[2]!!.bytes), 1e-6)
        assertEquals(15.0, decodeDouble(luxFields[3]!!.bytes), 1e-6)
    }

    @Test
    fun iccoa1xControlMessagesMatchV164Spec() {
        // GetPortRequest / GetPortResponse
        val reqSensor = ProtoWire.Writer().apply { writeInt32Force(1, IccoaProto.PortServerType.SENSOR) }.toByteArray()
        assertEquals(IccoaProto.PortServerType.SENSOR, IccoaProto.decodeGetPortRequest(reqSensor))
        assertEquals(IccoaProto.Ports.SENSOR, IccoaSessionServer.resolveServerPort(IccoaProto.PortServerType.SENSOR))
        assertEquals(IccoaProto.Ports.MEDIA, IccoaSessionServer.resolveServerPort(IccoaProto.PortServerType.AUDIO))
        assertEquals(IccoaProto.Ports.UIBC, IccoaSessionServer.resolveServerPort(IccoaProto.PortServerType.UIBC))
        assertEquals(0, IccoaSessionServer.resolveServerPort(99))

        val portRespFields = ProtoWire.readFields(IccoaProto.encodeGetPortResponse(true, 57239)).associateBy { it.number }
        assertEquals(1L, portRespFields[1]!!.varint)
        assertEquals(57239L, portRespFields[2]!!.varint)

        // NotifyMirrorState
        val mirrorRaw = ProtoWire.Writer().apply { writeInt32Force(1, IccoaProto.MirrorState.GO_TO_DESKTOP) }.toByteArray()
        assertEquals(IccoaProto.MirrorState.GO_TO_DESKTOP, IccoaProto.decodeNotifyMirrorState(mirrorRaw))

        // NotifyPhoneState (method=9 seen in Xiaomi Redmi K40 log)
        val psRaw = ProtoWire.Writer().apply {
            writeInt32Force(1, 3) // OFFHOOK
            writeBool(2, true)
            writeBool(4, true)
            writeBool(6, true)
        }.toByteArray()
        val ps = IccoaProto.decodeNotifyPhoneState(psRaw)
        assertEquals(3, ps.callState)
        assertTrue(ps.isScreenLocked)
        assertFalse(ps.isWechatQqCall)
        assertTrue(ps.isVoiceAssistantActive)
        assertFalse(ps.isLowPower)
        assertTrue(ps.isOverheat)

        // BluetoothMacInfo (method=22 seen in Xiaomi Redmi K40 log)
        val btRaw = ProtoWire.Writer().apply {
            writeInt32Force(1, 0)
            writeString(2, "28:0F:EB:47:3C:59")
            writeString(3, "32:CE:1D:C9:C5:18")
        }.toByteArray()
        val bt = IccoaProto.decodeBluetoothMacInfo(btRaw)
        assertEquals(0, bt.opType)
        assertEquals("28:0F:EB:47:3C:59", bt.btMac)
        assertEquals("32:CE:1D:C9:C5:18", bt.origBtMac)

        // AppListChanged (packed repeated int32 + repeated varint)
        val packedRaw = ProtoWire.Writer().apply {
            writeBytes(1, byteArrayOf(5, 12, 18))
            writeInt32Force(2, IccoaProto.AppListState.UPDATED)
        }.toByteArray()
        val packed = IccoaProto.decodeAppListChanged(packedRaw)
        assertEquals(listOf(5, 12, 18), packed.appIds)
        assertEquals(IccoaProto.AppListState.UPDATED, packed.state)

        val unpackedRaw = ProtoWire.Writer().apply {
            writeInt32Force(1, 7)
            writeInt32Force(1, 9)
            writeInt32Force(2, IccoaProto.AppListState.INSTALLED)
        }.toByteArray()
        val unpacked = IccoaProto.decodeAppListChanged(unpackedRaw)
        assertEquals(listOf(7, 9), unpacked.appIds)
        assertEquals(IccoaProto.AppListState.INSTALLED, unpacked.state)

        // NotifySwitchDayOrNight (method=15)
        val dayFields = ProtoWire.readFields(IccoaProto.encodeNotifySwitchDayOrNight(false)).associateBy { it.number }
        val nightFields = ProtoWire.readFields(IccoaProto.encodeNotifySwitchDayOrNight(true)).associateBy { it.number }
        assertEquals(IccoaProto.DayOrNightMode.DAY.toLong(), dayFields[1]!!.varint)
        assertEquals(IccoaProto.DayOrNightMode.NIGHT.toLong(), nightFields[1]!!.varint)
    }

    @Test
    fun sessionCompat1xAutoNegotiatesFromPhoneWorkModes() {
        // vivo 2.0 dual-stream phone (reports 0x800) auto-selects 2.0 mode
        assertFalse(
            IccoaSessionServer.resolveSessionCompat1x(
                phoneWorkModes = IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT,
                protocolCompat10Override = false,
            ),
        )
        // Xiaomi/OPPO 1.x phone (reports 0x5, no 0x800) auto-selects 1.x compat mode
        assertTrue(
            IccoaSessionServer.resolveSessionCompat1x(
                phoneWorkModes = 0x5,
                protocolCompat10Override = false,
            ),
        )
        // Manual override still forces 1.x compat even on a 2.0 phone
        assertTrue(
            IccoaSessionServer.resolveSessionCompat1x(
                phoneWorkModes = IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT,
                protocolCompat10Override = true,
            ),
        )
    }

    @Test
    fun wirelessBandLabelFollowsActualChannel() {
        assertEquals("2.4G", Wifi24gTransport.bandLabelForChannel(1))
        assertEquals("2.4G", Wifi24gTransport.bandLabelForChannel(6))
        assertEquals("2.4G", Wifi24gTransport.bandLabelForChannel(11))
        assertEquals("2.4G", Wifi24gTransport.bandLabelForChannel(14))
        assertEquals("5G", Wifi24gTransport.bandLabelForChannel(36))
        assertEquals("5G", Wifi24gTransport.bandLabelForChannel(149))
    }

    @Test
    fun iccoa1xSessionLocksEffectiveDesktopModeToScheme2() {
        assertEquals(
            com.lynkco.carlink.config.VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD,
            IccoaSessionServer.resolveEffectiveDesktopMode(
                sessionCompat1x = true,
                preferred = com.lynkco.carlink.config.VivoDesktopMode.FUSION_APPS_CLUSTER_MAP,
            ),
        )
        assertEquals(
            com.lynkco.carlink.config.VivoDesktopMode.FUSION_APPS_CLUSTER_MAP,
            IccoaSessionServer.resolveEffectiveDesktopMode(
                sessionCompat1x = false,
                preferred = com.lynkco.carlink.config.VivoDesktopMode.FUSION_APPS_CLUSTER_MAP,
            ),
        )
        // Center single-screen fusion apps depend on APP_FULLSCREEN_CAST (0x4), not 0x800
        assertTrue(IccoaSessionServer.supportsCenterFusionApps(0x5)) // Xiaomi 1.x: 0x1 | 0x4
        assertTrue(IccoaSessionServer.supportsCenterFusionApps(IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT))
        assertFalse(IccoaSessionServer.supportsCenterFusionApps(0x1)) // NORMAL_CAST mirror only
    }
}
