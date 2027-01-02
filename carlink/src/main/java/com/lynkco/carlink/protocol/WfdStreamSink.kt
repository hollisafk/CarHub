package com.lynkco.carlink.protocol

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin WFD / RTSP + RTP H.264/MPEG-TS + Android MediaCodec hardware sink.
 *
 * Two independent instances can run simultaneously:
 * - Primary channel   (channelId=1): RTSP 7236 / RTP 15550 -> Center display SurfaceView
 * - Secondary channel (channelId=2): RTSP 7246 / RTP 15560 -> Lynk&Co 820A Cluster map SurfaceView
 */
class WfdStreamSink(
    val channelId: Int,
    val rtspPort: Int,
    val rtpPort: Int,
    private val displayDpi: Int = 240,
    private val displayDpiProvider: () -> Int = { displayDpi },
    private val fusionSupportedProvider: () -> Boolean = { true },
    private val useTcpRtpProvider: () -> Boolean = { false },
    private val lowBandwidthClusterProvider: () -> Boolean = { false },
    private val primaryFpsProvider: () -> Int = { 60 },
    private val onLog: (String) -> Unit,
    private val onStreamState: (Boolean) -> Unit,
    private val onVideoSizeChanged: (Int, Int) -> Unit = { _, _ -> },
    private val onAudioFrame: (ByteArray) -> Unit = {},
    /** 调试用：裸包标定时把 ch=1 收到的原始载荷落盘，便于离线确认封装格式。 */
    private val dumpDirProvider: () -> java.io.File? = { null },
) {
    private data class QueuedVideoFrame(
        val data: ByteArray,
        val isIdr: Boolean,
        val isConfigOnly: Boolean = false,
    )

    private val running = AtomicBoolean(false)
    private val rtspConnecting = AtomicBoolean(false)
    @Volatile
    private var activeRtspSocket: Socket? = null
    private var rtpSocket: DatagramSocket? = null
    private var tcpRtpServerSocket: ServerSocket? = null
    private var tcpRtpSocket: Socket? = null
    private var rtpThread: Thread? = null
    private var tcpRtpThread: Thread? = null
    private var decoderThread: Thread? = null

    private val decodeQueue = LinkedBlockingQueue<QueuedVideoFrame>(
        VideoFeedQueuePolicy.capacityFor(primaryFpsProvider()),
    )

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var width: Int = 1920

    @Volatile
    private var height: Int = 1080

    private var codec: MediaCodec? = null
    private val codecLock = Any()
    private val surfaceEpoch = AtomicInteger(0)
    private val outputBufferInfo = MediaCodec.BufferInfo()
    private val frameReleasePacer = FrameReleasePacer(60f)
    private val keyframeRepairTracker = KeyframeRepairTracker()
    @Volatile
    private var lastIdrFedMs: Long = 0L
    @Volatile
    private var outputDroppedCount: Long = 0L

    private val rtspWriteLock = Any()
    @Volatile
    private var rtspWriter: BufferedWriter? = null
    @Volatile
    private var rtspSessionId: String = ""
    @Volatile
    private var rtspPresentationUrl: String = "rtsp://localhost/wfd1.0"
    private val rtspClientCseq = AtomicInteger(1)
    @Volatile
    private var videoPktSeen: Long = 0L
    @Volatile
    private var lastVideoPktAt: Long = 0L
    @Volatile
    private var tcpRtpPeer: String = ""
    @Volatile
    private var tcpRtpBytes: Long = 0L

    /** 手机在 M4 里声明 wfd_av_raw_packet:true 时置位：RTP 载荷是裸 H.264（非 MPEG-TS）。 */
    @Volatile
    private var rawPacketMode: Boolean = false

    /** 裸包模式下标定用：记录前几个非 TS 载荷的十六进制头，便于确认分包格式。 */
    private var rawProbeLogged: Int = 0
    private var rawNoStartCodeLogged: Int = 0
    private var rawAvccHypothesis: String = ""
    private var dumpStream: java.io.OutputStream? = null
    private var dumpBytes: Long = 0L
    private var h264PktsDropped: Int = 0

    /** 语音通道（AAC over RTP）统计与标定用字段。 */
    private var audioRtpPkts: Long = 0L
    private var audioRtpDumpStream: java.io.OutputStream? = null
    private var audioRtpDumpBytes: Long = 0L
    private var audioRtpAacFrames: Long = 0L
    private var audioRtpFormat: String = ""

    private var videoPid: Int = 0x1011
    private var videoPidLocked: Boolean = false
    private var audioPid: Int = 0x1100
    private var audioPidLocked: Boolean = false
    private var audioStreamId: Int = 0
    @Volatile
    private var cachedSps: ByteArray? = null
    @Volatile
    private var cachedPps: ByteArray? = null
    @Volatile
    private var cachedSpsPps: ByteArray? = null

    private var lastRtpSeq: Int = -1
    private var lastVideoCc: Int = -1
    private var lastAudioCc: Int = -1
    private var streamStarted: Boolean = false
    private var pesHeaderRemaining: Int = 0
    private var audioPesHeaderRemaining: Int = 0
    private var lastVideoPacketMs: Long = 0L
    @Volatile
    private var waitingForIdr: Boolean = true
    @Volatile
    private var waitingForIdrSinceMs: Long = 0L
    @Volatile
    private var lastIdrRequestTime: Long = 0L
    private var lastCodecInitAttemptTime: Long = 0L
    private var lastCcLossLogTime: Long = 0L
    private var pFramesSkippedWaitingForIdr: Int = 0
    private var framesRendered: Long = 0L

    /** 本次会话是否真的出过画（用于无线失败退避策略判断「握上了但没画面」）。 */
    val hasRenderedFrame: Boolean
        get() = framesRendered > 0L

    private val pesFrameBuf = ByteArrayOutputStream(256 * 1024)
    private val audioPesBuf = ByteArrayOutputStream(32 * 1024)
    private var framesDecoded = 0L
    private var audioFramesDemuxed = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        decoderThread = Thread({ runDecoderLoop() }, "WfdDec-$channelId").apply { start() }
        rtpThread = Thread({ runRtpReceiver() }, "WfdRtp-$channelId-$rtpPort").apply { start() }
        tcpRtpThread = Thread({ runTcpRtpServer() }, "WfdTcpRtpSrv-$channelId-$rtpPort").apply { start() }
        onLog("WFD Sink[ch=$channelId] RTP(UDP+TCP):$rtpPort ready (waiting for phone RTSP:$rtspPort)")
    }

    fun isRtspConnected(): Boolean =
        rtspWriter != null && rtspSessionId.isNotEmpty() && activeRtspSocket?.isClosed == false

    /** Gracefully sends RTSP TEARDOWN (when connected) and closes the RTSP/TCP-RTP peer. */
    fun teardownAndReset() {
        val session = rtspSessionId
        val url = rtspPresentationUrl
        val writer = rtspWriter
        if (writer != null && session.isNotEmpty()) {
            val req = buildString {
                append("TEARDOWN $url RTSP/1.0\r\n")
                append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                append("Session: $session\r\n\r\n")
            }
            Thread({
                try {
                    writeRtspLocked(writer, req)
                    onLog("RTSP[ch=$channelId] TX TEARDOWN -> $url (Session=$session)")
                } catch (_: Throwable) {
                } finally {
                    resetSession()
                }
            }, "WfdTeardown-$channelId").start()
        } else {
            resetSession()
        }
    }

    /** Force-closes any stale RTSP / TCP-RTP peer socket from a previous session while keeping listeners alive. */
    fun resetSession() {
        onLog("WFD Sink[ch=$channelId] resetSession (closing previous RTSP/TCP-RTP peer, clearing decoder queue)")
        try { activeRtspSocket?.close() } catch (_: Throwable) {}
        activeRtspSocket = null
        try { tcpRtpSocket?.close() } catch (_: Throwable) {}
        tcpRtpSocket = null
        synchronized(rtspWriteLock) {
            rtspWriter = null
            rtspSessionId = ""
            rtspPresentationUrl = "rtsp://localhost/wfd1.0"
            rtspClientCseq.set(1)
        }
        cachedSps = null
        cachedPps = null
        cachedSpsPps = null
        decodeQueue.clear()
        synchronized(codecLock) {
            frameReleasePacer.reset()
            keyframeRepairTracker.reset()
            lastIdrFedMs = 0L
            outputDroppedCount = 0L
        }
        synchronized(pesFrameBuf) {
            videoPidLocked = false
            audioPidLocked = false
            audioStreamId = 0
            lastRtpSeq = -1
            lastVideoCc = -1
            lastAudioCc = -1
            streamStarted = false
            pesHeaderRemaining = 0
            audioPesHeaderRemaining = 0
            lastVideoPacketMs = 0L
            waitingForIdr = true
            waitingForIdrSinceMs = 0L
            pFramesSkippedWaitingForIdr = 0
            pesFrameBuf.reset()
            audioPesBuf.reset()
        }
    }

    /** Connects as WFD Sink RTSP client to phone's NATIVE_LISTEN port (7236 or 7246). */
    fun connectToPhoneRtsp(phoneIp: String, forceReconnect: Boolean = false) {
        if (!running.get()) start()
        if (forceReconnect) {
            resetSession()
            rtspConnecting.set(false)
        } else if (isRtspConnected()) {
            onLog("WFD Sink[ch=$channelId] RTSP already connected -> requesting IDR")
            requestIdrFrame()
            return
        }
        if (!rtspConnecting.compareAndSet(false, true)) {
            onLog("WFD Sink[ch=$channelId] RTSP connect already in progress -> skipping duplicate")
            return
        }
        Thread({
            try {
                var attempts = 0
                while (running.get() && attempts < 10) {
                    attempts++
                    try {
                        onLog("WFD Sink[ch=$channelId] connecting RTSP -> $phoneIp:$rtspPort (try #$attempts)")
                        val sock = Socket()
                        sock.connect(InetSocketAddress(phoneIp, rtspPort), 3000)
                        sock.tcpNoDelay = true
                        rtspConnecting.set(false)
                        handleRtspClient(sock)
                        return@Thread
                    } catch (t: Throwable) {
                        if (attempts == 1 || attempts == 10) {
                            onLog("WFD Sink[ch=$channelId] RTSP connect #$attempts: ${t.message}")
                        }
                        try { Thread.sleep(600L) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            } finally {
                rtspConnecting.set(false)
            }
        }, "WfdRtspClient-$channelId").start()
    }

    fun attachSurface(newSurface: Surface?, w: Int, h: Int) {
        surfaceEpoch.incrementAndGet()
        var shouldRequestIdr = false
        synchronized(codecLock) {
            val isSameValidSurface = (surface == newSurface && newSurface != null && newSurface.isValid && codec != null)
            onLog(
                "WFD Sink[ch=$channelId] attachSurface: newValid=${newSurface?.isValid} ${w}x$h " +
                    "sameValid=$isSameValidSurface old=${surface != null} codec=${codec != null} running=${running.get()}",
            )
            surface = newSurface
            if (w > 0 && h > 0) {
                width = w
                height = h
            }
            if (isSameValidSurface) {
                return
            }
            decodeQueue.clear()
            releaseCodecLocked()
            // Never replay a stale cached IDR into a newly created codec (referencing an old GOP
            // causes severe garbled frames until the next live IDR arrives). Always wait for a fresh IDR.
            waitingForIdr = true
            waitingForIdrSinceMs = System.currentTimeMillis()
            pFramesSkippedWaitingForIdr = 0
            if (newSurface != null && newSurface.isValid && running.get()) {
                initCodecLocked(newSurface, width, height)
                shouldRequestIdr = true
            }
        }
        if (shouldRequestIdr) {
            requestIdrFrame()
        }
    }

    fun requestIdrFrameThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastIdrRequestTime > 300L) {
            lastIdrRequestTime = now
            requestIdrFrame()
        }
    }

    fun requestIdrFrame() {
        val w = rtspWriter ?: return
        val sid = rtspSessionId
        if (sid.isEmpty()) return
        val url = rtspPresentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
        Thread({
            try {
                val body = "wfd_idr_request\r\n"
                val cseq = rtspClientCseq.getAndIncrement()
                val req = buildString {
                    append("SET_PARAMETER $url RTSP/1.0\r\n")
                    append("CSeq: $cseq\r\n")
                    append("Session: $sid\r\n")
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ${body.length}\r\n\r\n")
                    append(body)
                }
                writeRtspLocked(w, req)
                onLog("RTSP[ch=$channelId] TX wfd_idr_request -> $url (CSeq=$cseq, Session=$sid)")
            } catch (_: Throwable) {
            }
        }, "WfdIdr-$channelId").start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        surfaceEpoch.incrementAndGet()
        try { activeRtspSocket?.close() } catch (_: Throwable) {}
        activeRtspSocket = null
        synchronized(rtspWriteLock) {
            rtspWriter = null
            rtspSessionId = ""
        }
        try { rtpSocket?.close() } catch (_: Throwable) {}
        try { tcpRtpSocket?.close() } catch (_: Throwable) {}
        try { tcpRtpServerSocket?.close() } catch (_: Throwable) {}
        decoderThread?.interrupt()
        decodeQueue.clear()
        synchronized(codecLock) {
            releaseCodecLocked()
        }
        onStreamState(false)
        onLog("WFD Sink[ch=$channelId] stopped")
    }

    private fun writeRtspLocked(writer: BufferedWriter, message: String) {
        synchronized(rtspWriteLock) {
            writer.write(message)
            writer.flush()
        }
    }

    private fun handleRtspClient(socket: Socket) {
        activeRtspSocket = socket
        val peerIp = socket.inetAddress.hostAddress ?: "192.168.49.200"
        onLog("WFD Sink[ch=$channelId] RTSP peer connected: $peerIp")
        var presentationUrl = "rtsp://$peerIp/wfd1.0/streamid=0"
        rtspPresentationUrl = presentationUrl
        var sessionId = ""
        rtspClientCseq.set(1)
        var m2Sent = false
        var playSent = false
        try {
            val input = java.io.BufferedInputStream(socket.getInputStream(), 65536)
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            synchronized(rtspWriteLock) {
                rtspWriter = writer
            }
            var interleavedCount = 0L
            // RTSP 控制连接上可能夹着二进制交织帧（'$' + channel + len + RTP），
            // 很多手机（小米 CarWith 就是一例）在 TCP 模式下直接走交织，而不是另开一条 RTP 连接。
            // 以前这里用 BufferedReader 读文本行，交织帧会被当成文本吞掉，表现就是「握手全成功、画面全黑」。
            val onInterleaved: (ByteArray, Int) -> Unit = { payload, len ->
                interleavedCount++
                if (interleavedCount == 1L) {
                    onLog("WFD Sink[ch=$channelId] RTSP interleaved RTP #1 (len=$len)")
                }
                if (len > 12) processRtpPacket(payload, len, interleavedCount, "TCP-IL")
            }
            while (running.get() && !socket.isClosed) {
                val reqLine = readRtspLine(input, onInterleaved) ?: break
                if (reqLine.isBlank()) continue
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readRtspLine(input, onInterleaved) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }
                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLen > 0) {
                    val bodyBytes = ByteArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = input.read(bodyBytes, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(bodyBytes, 0, read)
                } else {
                    ""
                }
                onLog("RTSP[ch=$channelId] RX: $reqLine | body=${body.replace("\r\n", "; ").take(600)}")

                // Response from phone to our M2/M6/M7/IDR requests
                if (reqLine.startsWith("RTSP/1.0")) {
                    if (!playSent) {
                        headers["session"]?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            sessionId = it
                            rtspSessionId = it
                            playSent = true
                            val transport = headers["transport"].orEmpty()
                            if (transport.isNotEmpty()) {
                                onLog("RTSP[ch=$channelId] M6 Transport=$transport")
                            }
                            val playReq = buildString {
                                append("PLAY $presentationUrl RTSP/1.0\r\n")
                                append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                                append("Session: $sessionId\r\n\r\n")
                            }
                            writeRtspLocked(writer, playReq)
                            onLog("RTSP[ch=$channelId] TX M7 PLAY (Session=$sessionId)")
                            // 每次会话从零开始统计，否则看门狗会把上一轮的计数当成“画面在来”，
                            // 既误报也不再补发 wfd_idr_request。
                            videoPktSeen = 0L
                            lastVideoPktAt = 0L
                            onStreamState(true)
                            startVideoWatchdog()
                            // Miracast 源不一定自己起编码器，PLAY 后主动要一个关键帧（标准 M16）。
                            requestIdrFrameThrottled()
                        }
                    }
                    continue
                }

                // Extract wfd_presentation_URL from M4 SET_PARAMETER
                for (bLine in body.split("\r\n", "\n")) {
                    if (bLine.startsWith("wfd_presentation_URL:")) {
                        val url = bLine.substringAfter(':').trim().substringBefore(' ').trim()
                        if (url.startsWith("rtsp://")) {
                            presentationUrl = url
                            rtspPresentationUrl = url
                        }
                    }
                    if (bLine.startsWith("wfd_av_raw_packet:")) {
                        val v = bLine.substringAfter(':').trim().equals("true", ignoreCase = true)
                        if (v != rawPacketMode) {
                            rawPacketMode = v
                            rawProbeLogged = 0
                            onLog("RTSP[ch=$channelId] phone wfd_av_raw_packet=$v -> sink ${if (v) "plain H.264" else "MPEG-TS"} mode")
                        }
                    }
                    if (bLine.startsWith("ovm_control_capability:")) {
                        onLog("RTSP[ch=$channelId] phone ovm_control: ${bLine.substringAfter(':').trim()}")
                    }
                }

                val cseq = headers["cseq"] ?: "1"
                val resp = buildRtspResponse(reqLine, cseq, body)
                if (reqLine.startsWith("GET_PARAMETER")) {
                    // 手机（CarWith 4.x 等）会一次问多个能力键，缺一个就可能整轮放弃，
                    // 所以把“它问的”和“我们答的”都完整记下来便于比对。
                    onLog("RTSP[ch=$channelId] M3 CAPS reply: ${resp.substringAfter("\r\n\r\n", "").replace("\r\n", "; ")}")
                }
                writeRtspLocked(writer, resp)

                // M2: after replying to M1 OPTIONS, send our OPTIONS to phone
                if (reqLine.startsWith("OPTIONS") && !m2Sent) {
                    m2Sent = true
                    val m2 = buildString {
                        append("OPTIONS * RTSP/1.0\r\n")
                        append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                        append("Require: org.wfa.wfd1.0\r\n\r\n")
                    }
                    writeRtspLocked(writer, m2)
                    onLog("RTSP[ch=$channelId] TX M2 OPTIONS")
                }

                // M5 -> M6: phone sent wfd_trigger_method: SETUP -> we send SETUP!
                if (reqLine.startsWith("SET_PARAMETER") && body.contains("wfd_trigger_method") && body.contains("SETUP")) {
                    val proto = if (useTcpRtpProvider()) "TCP" else "UDP"
                    val m6 = buildString {
                        append("SETUP $presentationUrl RTSP/1.0\r\n")
                        append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                        append("Transport: RTP/AVP/$proto;unicast;client_port=$rtpPort\r\n\r\n")
                    }
                    writeRtspLocked(writer, m6)
                    onLog("RTSP[ch=$channelId] TX M6 SETUP -> $presentationUrl (proto=$proto, rtpPort=$rtpPort)")
                }

                if (reqLine.startsWith("TEARDOWN")) {
                    onStreamState(false)
                    break
                }
            }
        } catch (t: Throwable) {
            onLog("RTSP[ch=$channelId] loop ended: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            val isCurrent = (activeRtspSocket === socket)
            if (isCurrent) {
                activeRtspSocket = null
                synchronized(rtspWriteLock) {
                    rtspWriter = null
                    rtspSessionId = ""
                }
                try { tcpRtpSocket?.close() } catch (_: Throwable) {}
                tcpRtpSocket = null
            }
            try { socket.close() } catch (_: Throwable) {}
            if (isCurrent) {
                onStreamState(false)
            }
        }
    }

    /**
     * 读一行 RTSP 文本，同时把中间夹着的 RTP 交织帧（`$` + channel + 2B length + payload）
     * 交给 [onInterleaved]，保证 TCP 模式下视频不会被文本读取器吞掉。
     */
    private fun readRtspLine(input: java.io.InputStream, onInterleaved: (ByteArray, Int) -> Unit): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 0x24 && sb.isEmpty()) {
                val hdr = ByteArray(3)
                if (!readFully(input, hdr, 3)) return null
                val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                val payload = ByteArray(len)
                if (!readFully(input, payload, len)) return null
                onInterleaved(payload, len)
                continue
            }
            if (b == 0x0A && prev == 0x0D) {
                sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    /** Standard WFD M1..M7 RTSP responder advertising our RTP port and H.264 capability. */
    fun buildRtspResponse(requestLine: String, cseq: String, body: String): String {
        val method = requestLine.substringBefore(' ').trim().uppercase()
        return when (method) {
            "OPTIONS" -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n")
                append("Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN\r\n\r\n")
            }
            "GET_PARAMETER" -> {
                val respBody = buildString {
                    // 关键：这张能力表必须“无条件全量”答回去，不能等手机问了才答。
                    // CarWith 4.x 的 M1 只问 4 个键，然后根据我们 M3 里出现的键决定 M4 回什么；
                    // 少答一项（ovm_control_capability / wfd_audio_latency / wfd_av_raw_packet …），
                    // 它 M4 就少回一项，PLAY 之后一个包都不发（黑屏）。此表与可用的
                    // ICCOA 车机端实现对齐，改任何一行前先确认不会让手机少回字段。
                    val proto = if (useTcpRtpProvider()) "TCP" else "UDP"
                    val isClusterLowBw = channelId == 2 && lowBandwidthClusterProvider()
                    val dispW = if (isClusterLowBw) 1280 else width.coerceAtLeast(1280)
                    val dispH = if (isClusterLowBw) 480 else height.coerceAtLeast(480)
                    val dispFps = primaryFpsProvider().coerceIn(30, 60)
                    append("wfd_car_display_mode: mode=0;display=$dispW:$dispH;dpi=${displayDpiProvider()};fps=$dispFps\r\n")
                    // 全分辨率 / 全帧率 / 全 level：只给 1080p30|720p30 时，4.x 选不到缩放分辨率就放弃。
                    append("wfd_video_formats: 28 00 01 01 ffffffff ffffffff ffffffff 00 0000 0000 00 none none\r\n")
                    append("wfd_audio_codecs: AAC 0000000F 00\r\n")
                    append("wfd_client_rtp_ports: RTP/AVP/$proto;unicast $rtpPort 0 mode=play\r\n")
                    append("wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch;hidc_cap_list=none;port=none;uibc_encrypted=true\r\n")
                    append("ovm_control_capability: supported\r\n")
                    append("wfd_standby_resume_capability: supported\r\n")
                    append("wfd_audio_latency: 506\r\n")
                    append("wfd_av_raw_packet: true\r\n")
                    // 4.x 的其余开关，明确回 false，避免它认为字段缺失。
                    append("wfd_av_usexdp: false\r\n")
                    append("support_single_rtp: false\r\n")
                    append("support_rtplite: false\r\n")
                    if (fusionSupportedProvider()) append("iccoa_support_fusion: supported\r\n")
                }
                buildString {
                    append("RTSP/1.0 200 OK\r\n")
                    append("CSeq: $cseq\r\n")
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ${respBody.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
                    append(respBody)
                }
            }
            "SETUP" -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n")
                append("Session: LYNKCO$channelId;timeout=60\r\n")
                append("Transport: RTP/AVP/UDP;unicast;client_port=$rtpPort;server_port=$rtpPort\r\n\r\n")
            }
            else -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n\r\n")
            }
        }
    }

    /** FU-A 分片重组缓冲。 */
    private val h264Assembling = ByteArrayOutputStream(256 * 1024)
    private var h264AssemblingActive: Boolean = false

    /**
     * CarWith 4.x 投的是标准 H.264 over RTP（RFC 6184），不是 MPEG-TS 也不是 AVCC：
     * - 0x18 (type 24) STAP-A：1 字节头 + 若干 [2字节大端长度][NAL]，SPS/PPS 就装在这里；
     * - 0x7C (type 28) FU-A：FU header 的 S/E 位标记一帧的首尾，需要重组；
     * - type 1..23：单片 NAL 直接成帧。
     * 返回一个已经带 00 00 00 01 起始码的完整访问单元（AU），无完整帧时返回 null。
     */
    private fun depacketizeH264(payload: ByteArray): ByteArray? {
        if (payload.isEmpty()) return null
        val t = payload[0].toInt() and 0x1F
        when {
            t == 24 -> { // STAP-A
                val out = ByteArrayOutputStream(payload.size + 16)
                var p = 1
                while (p + 2 <= payload.size) {
                    val n = ((payload[p].toInt() and 0xFF) shl 8) or (payload[p + 1].toInt() and 0xFF)
                    p += 2
                    if (n <= 0 || p + n > payload.size) break
                    out.write(byteArrayOf(0, 0, 0, 1))
                    out.write(payload, p, n)
                    p += n
                }
                return if (out.size() > 0) out.toByteArray() else null
            }
            t == 28 -> { // FU-A
                if (payload.size < 3) return null
                val fu = payload[1].toInt() and 0xFF
                val start = (fu and 0x80) != 0
                val end = (fu and 0x40) != 0
                val nalType = fu and 0x1F
                if (start) {
                    h264Assembling.reset()
                    h264Assembling.write(byteArrayOf(0, 0, 0, 1))
                    h264Assembling.write((payload[0].toInt() and 0xE0) or nalType)
                    h264AssemblingActive = true
                }
                if (!h264AssemblingActive) return null
                h264Assembling.write(payload, 2, payload.size - 2)
                if (end) {
                    h264AssemblingActive = false
                    val au = h264Assembling.toByteArray()
                    h264Assembling.reset()
                    return au
                }
                return null
            }
            t in 1..23 -> { // 单片 NAL
                val out = ByteArray(payload.size + 4)
                out[3] = 1
                System.arraycopy(payload, 0, out, 4, payload.size)
                return out
            }
            else -> return null
        }
    }

    /**
     * 音频 RTP（pt=96，AAC）。CarWith 4.x 把音频放在同一路 RTP 会话里，格式一般是
     * RFC 3640 mpeg4-generic：2 字节 AU-headers-length（单位 bit）+ 每帧 2 字节
     * (13bit size | 3bit index) + AU 数据；也可能是带 ADTS 头的裸帧。
     * 这里自适应识别，统一补成 ADTS 交给 IccoaAudioPlayer 的 AAC 解码通路。
     */
    private fun handleAudioRtp(payloadType: Int, payload: ByteArray) {
        if (payload.isEmpty()) return
        audioRtpPkts++
        val n = audioRtpPkts
        if (n == 1L || n == 5L || n % 500L == 0L) {
            val headHex = payload.take(12).joinToString(" ") { "%02X".format(it) }
            onLog(
                "WFD Sink[ch=$channelId] RTP audio #$n (pt=$payloadType, ${payload.size}B, " +
                    "fmt=$audioRtpFormat, head=[$headHex])"
            )
        }
        dumpAudioPayload(payload)

        if ((payload[0].toInt() and 0xFF) == 0xFF && (payload[1].toInt() and 0xF0) == 0xF0) {
            // 已经是 ADTS：直接交给解码器（里面能自动分帧）
            audioRtpFormat = if (audioRtpFormat.isEmpty()) "adts" else audioRtpFormat
            audioRtpAacFrames++
            onAudioFrame(payload)
            return
        }

        // RFC 3640 AAC-hbr：AU-headers-length 以 bit 计，正常是 16 的倍数且很小
        if (payload.size >= 4) {
            val headersBits = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            if (headersBits in 16..(8 * 64) && headersBits % 16 == 0) {
                val auCount = headersBits / 16
                val dataStart = 2 + headersBits / 8
                if (dataStart <= payload.size) {
                    var cursor = dataStart
                    var ok = true
                    val sizes = IntArray(auCount)
                    for (k in 0 until auCount) {
                        val h = 2 + k * 2
                        val auSize = ((payload[h].toInt() and 0xFF) shl 5) or
                            ((payload[h + 1].toInt() and 0xFF) ushr 3)
                        sizes[k] = auSize
                        if (auSize <= 0 || cursor + auSize > payload.size) {
                            ok = false
                            break
                        }
                        cursor += auSize
                    }
                    if (ok) {
                        if (audioRtpFormat.isEmpty()) audioRtpFormat = "rfc3640"
                        cursor = dataStart
                        for (k in 0 until auCount) {
                            val au = payload.copyOfRange(cursor, cursor + sizes[k])
                            cursor += sizes[k]
                            onAudioFrame(wrapAdts(au))
                            audioRtpAacFrames++
                        }
                        return
                    }
                }
            }
        }

        // 兜底：当作裸 AU 补 ADTS 头再送解码器
        if (audioRtpFormat.isEmpty()) audioRtpFormat = "raw-au"
        audioRtpAacFrames++
        onAudioFrame(wrapAdts(payload))
    }

    /** 给不带 ADTS 头的 AAC 原始帧补 7 字节 ADTS 头（LC / 48kHz / 立体声）。 */
    private fun wrapAdts(au: ByteArray): ByteArray {
        val out = ByteArray(au.size + 7)
        val frameLen = au.size + 7
        out[0] = 0xFF.toByte()
        out[1] = 0xF1.toByte() // MPEG-4, layer 0, no CRC
        out[2] = (((1 and 0x03) shl 6) + (3 shl 2) + ((2 shr 2) and 0x01)).toByte() // profile=LC, srIdx=3(48k), ch high bit
        out[3] = (((2 and 0x03) shl 6) + ((frameLen shr 11) and 0x03)).toByte()
        out[4] = ((frameLen shr 3) and 0xFF).toByte()
        out[5] = (((frameLen and 0x07) shl 5) + 0x1F).toByte()
        out[6] = 0xFC.toByte()
        System.arraycopy(au, 0, out, 7, au.size)
        return out
    }

    /** 音频标定：pt!=97/33 的载荷按 [4字节小端长度][载荷] 落盘，最多 2MB。 */
    private fun dumpAudioPayload(payload: ByteArray) {
        if (channelId != 1) return
        try {
            if (audioRtpDumpStream == null) {
                if (audioRtpDumpBytes > 0L) return
                val dir = dumpDirProvider() ?: return
                if (!dir.exists()) dir.mkdirs()
                val f = java.io.File(dir, "audio_ch1.bin")
                audioRtpDumpStream = java.io.BufferedOutputStream(java.io.FileOutputStream(f, false), 1 shl 16)
                onLog("WFD Sink[ch=$channelId] audio dump -> ${f.absolutePath}")
            }
            val out = audioRtpDumpStream ?: return
            val len = payload.size
            out.write(
                byteArrayOf(
                    (len and 0xFF).toByte(),
                    ((len shr 8) and 0xFF).toByte(),
                    ((len shr 16) and 0xFF).toByte(),
                    ((len shr 24) and 0xFF).toByte(),
                )
            )
            out.write(payload)
            audioRtpDumpBytes += len + 4L
            if (audioRtpDumpBytes >= 2L * 1024 * 1024) {
                try { out.flush(); out.close() } catch (_: Throwable) {}
                audioRtpDumpStream = null
                onLog("WFD Sink[ch=$channelId] audio dump finished ($audioRtpDumpBytes B)")
            }
        } catch (_: Throwable) {
        }
    }

    /** 裸包标定：把 ch=1 收到的载荷按 [4字节小端长度][载荷] 连续写盘，最多 4MB。 */
    private fun dumpRawPayload(payload: ByteArray) {
        if (channelId != 1) return
        try {
            if (dumpStream == null) {
                if (dumpBytes > 0L) return
                val dir = dumpDirProvider() ?: return
                if (!dir.exists()) dir.mkdirs()
                val f = java.io.File(dir, "raw_ch1.bin")
                dumpStream = java.io.BufferedOutputStream(java.io.FileOutputStream(f, false), 1 shl 16)
                onLog("WFD Sink[ch=$channelId] raw dump -> ${f.absolutePath}")
            }
            val out = dumpStream ?: return
            val len = payload.size
            out.write(
                byteArrayOf(
                    (len and 0xFF).toByte(),
                    ((len shr 8) and 0xFF).toByte(),
                    ((len shr 16) and 0xFF).toByte(),
                    ((len shr 24) and 0xFF).toByte(),
                )
            )
            out.write(payload)
            dumpBytes += payload.size + 4L
            if (dumpBytes >= 4L * 1024 * 1024) {
                out.flush()
                out.close()
                dumpStream = null
                onLog("WFD Sink[ch=$channelId] raw dump finished ($dumpBytes B)")
            }
        } catch (t: Throwable) {
            onLog("WFD Sink[ch=$channelId] raw dump err: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 把 [长度前缀][NAL][长度前缀][NAL]... 形式的裸包转成 Annex-B。
     * 依次试 4 字节大端 / 2 字节大端 / 2 字节小端 / 1 字节，只有当整包能被“恰好消费完”
     * 且每个 NAL 头合法时才采用，避免把正常 H.264 误判成长度前缀。
     */
    private fun tryAvccToAnnexB(src: ByteArray): ByteArray? {
        if (src.size < 6) return null
        val hypotheses = listOf(4 to false, 2 to false, 2 to true, 1 to false)
        for ((lenBytes, littleEndian) in hypotheses) {
            val nals = ArrayList<Pair<Int, Int>>() // 起始偏移 to 长度
            var p = 0
            var ok = true
            while (p + lenBytes <= src.size) {
                var n = 0
                if (littleEndian) {
                    for (i in lenBytes - 1 downTo 0) n = (n shl 8) or (src[p + i].toInt() and 0xFF)
                } else {
                    for (i in 0 until lenBytes) n = (n shl 8) or (src[p + i].toInt() and 0xFF)
                }
                val start = p + lenBytes
                if (n <= 0 || start + n > src.size) {
                    ok = false
                    break
                }
                val nalType = src[start].toInt() and 0x1F
                if (nalType == 0 || nalType > 24) {
                    ok = false
                    break
                }
                nals.add(start to n)
                p = start + n
            }
            if (!ok || nals.isEmpty() || p != src.size) continue
            val out = java.io.ByteArrayOutputStream(src.size + nals.size * 4)
            for ((start, n) in nals) {
                out.write(byteArrayOf(0, 0, 0, 1))
                out.write(src, start, n)
            }
            if (rawAvccHypothesis != "$lenBytes/${if (littleEndian) "LE" else "BE"}") {
                rawAvccHypothesis = "$lenBytes/${if (littleEndian) "LE" else "BE"}"
                val types = nals.take(8).joinToString(",") { (src[it.first].toInt() and 0x1F).toString() }
                onLog("WFD Sink[ch=$channelId] raw AVCC detected: lenPrefix=$rawAvccHypothesis nals=${nals.size} types=[$types] (${src.size}B)")
            }
            return out.toByteArray()
        }
        return null
    }

    /**
     * 诊断用视频看门狗：M7 PLAY 之后如果 2 秒内一个视频 RTP 包都没有，就把“手机零发送”这件事
     * 明确写进日志（含 TCP-RTP 对端、累计字节数），并周期性发 wfd_idr_request 催促手机编码器。
     * 只做观测与催促，不改变投屏协议流程。
     */
    private fun startVideoWatchdog() {
        if (!running.get()) return
        Thread({
            var lastSeen = -1L
            var idleSeconds = 0
            while (running.get() && idleSeconds < 20) {
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!running.get()) return@Thread
                val seen = videoPktSeen
                if (seen == 0L) {
                    idleSeconds++
                    onLog(
                        "WFD Sink[ch=$channelId] VIDEO WATCHDOG: no video RTP yet (${idleSeconds}s after PLAY, " +
                            "tcpPeer=${tcpRtpPeer.ifEmpty { "-" }}, tcpBytes=$tcpRtpBytes, rtspUrl=$rtspPresentationUrl) -> requesting IDR",
                    )
                    requestIdrFrameThrottled()
                } else if (seen != lastSeen) {
                    onLog("WFD Sink[ch=$channelId] VIDEO WATCHDOG: video flowing (pkts=$seen)")
                    lastSeen = seen
                    idleSeconds = 0
                }
            }
        }, "WfdVideoWatchdog-$channelId").start()
    }

    private fun runRtpReceiver() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 4 * 1024 * 1024
                soTimeout = 45
                bind(InetSocketAddress(rtpPort))
            }
            rtpSocket = sock
            val buf = ByteArray(65535)
            val pkt = DatagramPacket(buf, buf.size)
            var pktCount = 0L
            while (running.get()) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                } catch (_: java.net.SocketTimeoutException) {
                    checkAndFlushIdlePesFrame()
                    continue
                }
                val len = pkt.length
                if (len <= 12) continue
                pktCount++
                processRtpPacket(buf, len, pktCount, "UDP")
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("WFD Sink[ch=$channelId] RTP err: ${t.message}")
        }
    }

    private fun runTcpRtpServer() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(rtpPort))
            }
            tcpRtpServerSocket = srv
            while (running.get() && !srv.isClosed) {
                val sock = try {
                    srv.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                try { tcpRtpSocket?.close() } catch (_: Throwable) {}
                tcpRtpSocket = sock
                onLog("WFD Sink[ch=$channelId] TCP-RTP peer accepted: ${sock.inetAddress.hostAddress}:${sock.port}")
                tcpRtpPeer = "${sock.inetAddress.hostAddress}:${sock.port}"
                consumeTcpRtp(sock)
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("WFD Sink[ch=$channelId] TCP-RTP server err: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { tcpRtpServerSocket?.close() } catch (_: Throwable) {}
            tcpRtpServerSocket = null
        }
    }

    /** 手机回连后消费这条 TCP-RTP 连接。 */
    private fun consumeTcpRtp(sock: Socket) {
        sock.receiveBufferSize = 2 * 1024 * 1024
        sock.tcpNoDelay = true
        sock.soTimeout = 45
        tcpRtpBytes = 0L
        try {
            val bis = java.io.BufferedInputStream(sock.getInputStream(), 65536)
            val lenHdr = ByteArray(2)
            val buf = ByteArray(65535)
            var pktCount = 0L
            while (running.get() && !sock.isClosed) {
                val len = readTcpRtpFrame(
                    input = bis,
                    lenHdr = lenHdr,
                    buf = buf,
                    isRunning = { running.get() && !sock.isClosed },
                    onIdleTimeout = { checkAndFlushIdlePesFrame() },
                )
                if (len == 0) {
                    onLog("WFD Sink[ch=$channelId] TCP-RTP peer EOF (frames=$pktCount, bytes=$tcpRtpBytes)")
                    break
                }
                if (len < 0) {
                    onLog("WFD Sink[ch=$channelId] TCP-RTP invalid frame header (${"%02X %02X".format(lenHdr[0], lenHdr[1])})")
                    break
                }
                tcpRtpBytes += len.toLong()
                if (len <= 12) continue
                pktCount++
                processRtpPacket(buf, len, pktCount, "TCP")
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("WFD Sink[ch=$channelId] TCP-RTP peer closed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { sock.close() } catch (_: Throwable) {}
            if (tcpRtpSocket === sock) tcpRtpSocket = null
        }
    }

    internal data class RtpHeaderInfo(
        val payloadType: Int,
        val marker: Boolean,
        val sequenceNumber: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    internal fun parseRtpHeader(buf: ByteArray, len: Int): RtpHeaderInfo? {
        if (len <= 12) return null
        val b0 = buf[0].toInt() and 0xFF
        val version = (b0 ushr 6) and 0x03
        if (version != 2) return null
        val hasPadding = (b0 and 0x20) != 0
        val hasExtension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F
        val b1 = buf[1].toInt() and 0xFF
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7F
        val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)

        var headerLen = 12 + csrcCount * 4
        if (headerLen > len) return null
        if (hasExtension) {
            if (headerLen + 4 > len) return null
            val extWords = ((buf[headerLen + 2].toInt() and 0xFF) shl 8) or (buf[headerLen + 3].toInt() and 0xFF)
            headerLen += 4 + extWords * 4
            if (headerLen > len) return null
        }
        var payloadEnd = len
        if (hasPadding) {
            val padLen = buf[len - 1].toInt() and 0xFF
            if (padLen in 1..(payloadEnd - headerLen)) {
                payloadEnd -= padLen
            } else {
                return null
            }
        }
        val payloadLen = payloadEnd - headerLen
        if (payloadLen <= 0) return null
        return RtpHeaderInfo(payloadType, marker, seq, headerLen, payloadLen)
    }

    internal fun isWaitingForIdr(): Boolean = waitingForIdr

    internal fun processRtpPacket(buf: ByteArray, len: Int, pktCount: Long, mode: String) {
        val rtp = parseRtpHeader(buf, len)
        if (rtp == null) {
            if (pktCount == 1L) {
                val head = buf.take(minOf(16, len)).joinToString(" ") { "%02X".format(it) }
                onLog("WFD Sink[ch=$channelId] RTP($mode) non-RTP pkt #1 (len=$len, head=[$head])")
            }
            return
        }
        videoPktSeen++
        lastVideoPktAt = System.currentTimeMillis()
        if (pktCount == 1L || pktCount % 300L == 0L) {
            onLog("WFD Sink[ch=$channelId] RTP($mode) rx #$pktCount (len=$len, pt=${rtp.payloadType}, seq=${rtp.sequenceNumber})")
        }

        // Detect UDP out-of-order / duplicate packets. For MPEG-TS (pt=33), video loss is
        // tracked accurately by videoPid's TS Continuity Counter (avoids false positives when
        // the phone shares RTP seq across channels or non-video packets).
        if (mode == "UDP") {
            synchronized(pesFrameBuf) {
                if (lastRtpSeq >= 0) {
                    val delta = (rtp.sequenceNumber - lastRtpSeq).toShort().toInt()
                    if (delta <= 0 && delta > -1000) {
                        // Duplicate or late out-of-order UDP packet: drop to avoid corrupting PES assembly
                        return
                    }
                    if (rtp.payloadType != 33 && delta > 1 && delta < 1000) {
                        handleVideoDiscontinuityLocked("RTP seq gap (${lastRtpSeq} -> ${rtp.sequenceNumber})")
                    }
                }
                lastRtpSeq = rtp.sequenceNumber
            }
        }

        if (rtp.payloadType == 33) {
            extractMpegTsVideo(buf, rtp.payloadOffset, rtp.payloadLength)
        } else if (rtp.payloadType != VIDEO_PAYLOAD_TYPE) {
            // 同一路 RTP 里混着视频(97)和音频(96=AAC)。之前把所有非 33 的包都当视频喂给
            // H.264 解包器，音频就被整段丢掉了，表现为"有画面无声音"。
            val audioPayload = buf.copyOfRange(rtp.payloadOffset, rtp.payloadOffset + rtp.payloadLength)
            handleAudioRtp(rtp.payloadType, audioPayload)
        } else {
            val payload = buf.copyOfRange(rtp.payloadOffset, rtp.payloadOffset + rtp.payloadLength)
            if (rawProbeLogged < 3) {
                rawProbeLogged++
                val head = payload.take(48).joinToString(" ") { "%02X".format(it) }
                onLog(
                    "WFD Sink[ch=$channelId] RAW probe #$rawProbeLogged (pt=${rtp.payloadType}, " +
                        "len=${payload.size}B, raw=$rawPacketMode, head=[$head])"
                )
            }
            if (rawPacketMode) dumpRawPayload(payload)
            val au = depacketizeH264(payload)
            if (au != null) {
                dispatchReadyVideoFrame(au)
            } else if (h264PktsDropped < 3) {
                h264PktsDropped++
                val headHex = payload.take(8).joinToString(" ") { "%02X".format(it) }
                onLog("WFD Sink[ch=$channelId] H.264 depacketizer ignored payload (pt=${rtp.payloadType}, ${payload.size}B, head=[$headHex])")
            }
        }
    }

    private fun handleVideoDiscontinuityLocked(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastCcLossLogTime > 2000L) {
            lastCcLossLogTime = now
            onLog("WFD Sink[ch=$channelId] Stream discontinuity ($reason) -> discarding partial frame & requesting IDR")
        }
        pesFrameBuf.reset()
        pesHeaderRemaining = 0
        streamStarted = false
        if (!waitingForIdr || waitingForIdrSinceMs == 0L) {
            waitingForIdrSinceMs = now
        }
        waitingForIdr = true
        pFramesSkippedWaitingForIdr = 0
        requestIdrFrameThrottled()
    }

    private fun emitWfdAudioFrame(rawPesPayload: ByteArray, streamId: Int) {
        if (rawPesPayload.isEmpty()) return
        val n = ++audioFramesDemuxed
        if (n == 1L || n % 250L == 0L) {
            val headHex = rawPesPayload.take(6).joinToString(" ") { "%02X".format(it) }
            onLog("WFD Sink[ch=$channelId] TS Audio #$n (sid=0x${Integer.toHexString(streamId)}, len=${rawPesPayload.size}B, head=[$headHex])")
        }
        // WFD LPCM Private Stream 1 (0xBD): 4-byte subheader (0xA0 ...) + big-endian 16-bit PCM
        if (streamId == 0xBD && rawPesPayload.size > 4 && (rawPesPayload[0].toInt() and 0xFF) == 0xA0) {
            val pcmLen = (rawPesPayload.size - 4) and 0xFFFFFFFE.toInt()
            if (pcmLen <= 0) return
            val lePcm = ByteArray(pcmLen)
            var i = 0
            while (i < pcmLen) {
                lePcm[i] = rawPesPayload[4 + i + 1]
                lePcm[i + 1] = rawPesPayload[4 + i]
                i += 2
            }
            onAudioFrame(lePcm)
        } else {
            onAudioFrame(rawPesPayload)
        }
    }

    data class NalSummary(
        val hasSps: Boolean,
        val hasPps: Boolean,
        val hasIdr: Boolean,
        val hasSlice: Boolean,
        val spsPpsBytes: ByteArray? = null,
        val spsBytes: ByteArray? = null,
        val ppsBytes: ByteArray? = null,
        val firstStartCodeOffset: Int = -1,
    )

    private data class NalSpan(
        val scStart: Int,
        val nalType: Int,
        var nalEnd: Int = -1,
    )

    internal fun parseNalSummary(au: ByteArray): NalSummary {
        var hasSps = false
        var hasPps = false
        var hasIdr = false
        var hasSlice = false
        var spsBytes: ByteArray? = null
        var ppsBytes: ByteArray? = null
        var spsPpsStart = -1
        var spsPpsEnd = -1

        val nals = ArrayList<NalSpan>(8)
        var i = 0
        val len = au.size
        while (i < len - 3) {
            val is3 = au[i] == 0x00.toByte() && au[i + 1] == 0x00.toByte() && au[i + 2] == 0x01.toByte()
            val is4 = i < len - 4 && au[i] == 0x00.toByte() && au[i + 1] == 0x00.toByte() && au[i + 2] == 0x00.toByte() && au[i + 3] == 0x01.toByte()
            if (is3 || is4) {
                val scLen = if (is4) 4 else 3
                val headerIdx = i + scLen
                if (headerIdx < len) {
                    val nalType = au[headerIdx].toInt() and 0x1F
                    if (nals.isNotEmpty()) {
                        nals.last().nalEnd = i
                    }
                    nals.add(NalSpan(i, nalType))
                }
                i += scLen
            } else {
                i++
            }
        }
        if (nals.isNotEmpty()) {
            nals.last().nalEnd = len
        }

        for (nal in nals) {
            when (nal.nalType) {
                7 -> {
                    hasSps = true
                    if (spsBytes == null && nal.nalEnd > nal.scStart) {
                        spsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                    }
                    if (spsPpsStart == -1) spsPpsStart = nal.scStart
                }
                8 -> {
                    hasPps = true
                    if (ppsBytes == null && nal.nalEnd > nal.scStart) {
                        ppsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                    }
                    if (spsPpsStart == -1) spsPpsStart = nal.scStart
                }
                5 -> {
                    hasIdr = true
                    hasSlice = true
                    if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                }
                1, 2, 3, 4 -> {
                    hasSlice = true
                    if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                }
            }
        }

        val spsPps = if (hasSps && hasPps && spsPpsStart != -1) {
            val end = if (spsPpsEnd > spsPpsStart) spsPpsEnd else len
            au.copyOfRange(spsPpsStart, end)
        } else null

        val firstScOffset = nals.firstOrNull()?.scStart ?: -1
        return NalSummary(hasSps, hasPps, hasIdr, hasSlice, spsPps, spsBytes, ppsBytes, firstScOffset)
    }

    internal fun extractMpegTsVideo(data: ByteArray, offset: Int, length: Int) {
        val readyFrames = ArrayList<ByteArray>(2)
        val readyAudio = ArrayList<Pair<ByteArray, Int>>(2)
        val nowMs = System.currentTimeMillis()
        synchronized(pesFrameBuf) {
            var pos = offset
            val end = offset + length
            while (pos + 188 <= end) {
                if (data[pos] != 0x47.toByte()) {
                    pos++
                    continue
                }
                val pusi = (data[pos + 1].toInt() and 0x40) != 0
                val pid = ((data[pos + 1].toInt() and 0x1F) shl 8) or (data[pos + 2].toInt() and 0xFF)
                val afc = (data[pos + 3].toInt() ushr 4) and 0x03
                val cc = data[pos + 3].toInt() and 0x0F

                if (afc == 1 || afc == 3) {
                    var p = pos + 4
                    var hasDiscontinuityIndicator = false
                    if (afc == 3) {
                        val adaptLen = data[p].toInt() and 0xFF
                        if (adaptLen >= 1 && p + 1 < pos + 188) {
                            hasDiscontinuityIndicator = (data[p + 1].toInt() and 0x80) != 0
                        }
                        p += 1 + adaptLen
                    }
                    if (p >= pos + 188) {
                        // Adaptation-only / zero-payload stuffing packet: per ISO 13818-1, CC does not increment
                        pos += 188
                        continue
                    }

                    // Auto-detect video PID (PES stream_id 0xE0..0xEF) & audio PID (0xC0..0xDF or 0xBD LPCM)
                    if (pusi && p + 4 <= pos + 188 &&
                        data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                    ) {
                        val sid = data[p + 3].toInt() and 0xFF
                        if (!videoPidLocked && (sid and 0xF0) == 0xE0) {
                            videoPid = pid
                            videoPidLocked = true
                            onLog("WFD Sink[ch=$channelId] auto-locked video PID=0x${Integer.toHexString(pid)}")
                        } else if (!audioPidLocked && pid != videoPid && ((sid and 0xE0) == 0xC0 || sid == 0xBD)) {
                            audioPid = pid
                            audioStreamId = sid
                            audioPidLocked = true
                            onLog("WFD Sink[ch=$channelId] auto-locked audio PID=0x${Integer.toHexString(pid)} (streamId=0x${Integer.toHexString(sid)})")
                        }
                    }

                    if (pid == videoPid) {
                        lastVideoPacketMs = nowMs
                        if (lastVideoCc >= 0 && !hasDiscontinuityIndicator) {
                            val expectedCc = (lastVideoCc + 1) and 0x0F
                            if (cc == lastVideoCc) {
                                // Duplicate TS packet, skip
                                pos += 188
                                continue
                            }
                            if (cc != expectedCc) {
                                // Any video TS packet loss (even between PES frames or while waitingForIdr)
                                // breaks the H.264 reference chain or tears an IDR frame -> ALWAYS discard
                                // partial PES, gate on the next intact IDR, and request a fresh keyframe.
                                handleVideoDiscontinuityLocked("TS CC exp=$expectedCc, got=$cc, rtpSeq=$lastRtpSeq, pusi=$pusi, buf=${pesFrameBuf.size()}B")
                                lastVideoCc = cc
                                if (!pusi) {
                                    // Tail of a corrupted PES packet — discard until next PUSI
                                    pos += 188
                                    continue
                                }
                            }
                        }
                        lastVideoCc = cc

                        if (pusi) {
                            if (streamStarted && pesFrameBuf.size() > 0) {
                                val currentBytes = pesFrameBuf.toByteArray()
                                val summary = parseNalSummary(currentBytes)
                                if (summary.hasSlice) {
                                    readyFrames.add(currentBytes)
                                    pesFrameBuf.reset()
                                }
                            }
                            streamStarted = true
                            pesHeaderRemaining = 0

                            if (p + 9 <= pos + 188 &&
                                data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                            ) {
                                val pesHeaderDataLen = data[p + 8].toInt() and 0xFF
                                val totalHeader = 9 + pesHeaderDataLen
                                val avail = pos + 188 - p
                                if (totalHeader <= avail) {
                                    p += totalHeader
                                    // Strip vivo ICCOA private 9-byte PES subheader ("1b1c1d1ef") before H.264 start code
                                    if (p + 9 <= pos + 188 &&
                                        data[p] == 0x31.toByte() && data[p + 1] == 0x62.toByte() &&
                                        data[p + 2] == 0x31.toByte() && data[p + 3] == 0x63.toByte() &&
                                        data[p + 4] == 0x31.toByte() && data[p + 5] == 0x64.toByte() &&
                                        data[p + 6] == 0x31.toByte() && data[p + 7] == 0x65.toByte() &&
                                        data[p + 8] == 0x66.toByte()
                                    ) {
                                        p += 9
                                    }
                                } else {
                                    pesHeaderRemaining = totalHeader - avail
                                    p = pos + 188
                                }
                            }
                        } else if (pesHeaderRemaining > 0) {
                            val skip = minOf(pesHeaderRemaining, pos + 188 - p)
                            pesHeaderRemaining -= skip
                            p += skip
                        }

                        if (streamStarted && p < pos + 188) {
                            pesFrameBuf.write(data, p, pos + 188 - p)
                            if (pesFrameBuf.size() > 4 * 1024 * 1024) {
                                handleVideoDiscontinuityLocked("PES buffer overflow > 4MB")
                            }
                        }
                    } else if (audioPidLocked && pid == audioPid) {
                        if (lastAudioCc >= 0) {
                            val expectedAudioCc = (lastAudioCc + 1) and 0x0F
                            if (cc == lastAudioCc) {
                                pos += 188
                                continue
                            }
                            if (cc != expectedAudioCc) {
                                audioPesBuf.reset()
                                audioPesHeaderRemaining = 0
                                lastAudioCc = cc
                                if (!pusi) {
                                    pos += 188
                                    continue
                                }
                            }
                        }
                        lastAudioCc = cc

                        if (pusi) {
                            if (audioPesBuf.size() > 0) {
                                readyAudio.add(audioPesBuf.toByteArray() to audioStreamId)
                                audioPesBuf.reset()
                            }
                            audioPesHeaderRemaining = 0
                            if (p + 9 <= pos + 188 &&
                                data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                            ) {
                                audioStreamId = data[p + 3].toInt() and 0xFF
                                val pesHeaderDataLen = data[p + 8].toInt() and 0xFF
                                val totalHeader = 9 + pesHeaderDataLen
                                val avail = pos + 188 - p
                                if (totalHeader <= avail) {
                                    p += totalHeader
                                } else {
                                    audioPesHeaderRemaining = totalHeader - avail
                                    p = pos + 188
                                }
                            }
                        } else if (audioPesHeaderRemaining > 0) {
                            val skip = minOf(audioPesHeaderRemaining, pos + 188 - p)
                            audioPesHeaderRemaining -= skip
                            p += skip
                        }

                        if (p < pos + 188) {
                            audioPesBuf.write(data, p, pos + 188 - p)
                            if (audioPesBuf.size() > MAX_AUDIO_PES_BYTES) {
                                audioPesBuf.reset()
                                audioPesHeaderRemaining = 0
                            }
                        }
                    }
                }
                pos += 188
            }
        }
        for (frameBytes in readyFrames) {
            dispatchReadyVideoFrame(frameBytes)
        }
        for ((audioBytes, sid) in readyAudio) {
            emitWfdAudioFrame(audioBytes, sid)
        }
    }

    internal fun checkAndFlushIdlePesFrameForTest(now: Long = System.currentTimeMillis()): ByteArray? {
        synchronized(pesFrameBuf) {
            val idleMs = if (lastVideoPacketMs > 0L) now - lastVideoPacketMs else 0L
            if (streamStarted && pesFrameBuf.size() > 0 && idleMs >= STATIC_FRAME_FLUSH_IDLE_MS) {
                val currentBytes = pesFrameBuf.toByteArray()
                val summary = parseNalSummary(currentBytes)
                if (summary.hasSlice) {
                    pesFrameBuf.reset()
                    return currentBytes
                }
            }
            return null
        }
    }

    internal fun feedPartialPesBytesForTest(bytes: ByteArray, timestampMs: Long) {
        synchronized(pesFrameBuf) {
            pesFrameBuf.write(bytes)
            streamStarted = true
            lastVideoPacketMs = timestampMs
        }
    }

    /**
     * Only flushes a pending PES frame when the video stream has been genuinely idle (>= 180ms)
     * on a static UI screen, avoiding mid-IDR truncation during normal 45ms Wi-Fi jitter.
     */
    private fun checkAndFlushIdlePesFrame() {
        val frameToDispatch: ByteArray?
        val now = System.currentTimeMillis()
        synchronized(pesFrameBuf) {
            val idleMs = if (lastVideoPacketMs > 0L) now - lastVideoPacketMs else 0L
            if (streamStarted && pesFrameBuf.size() > 0 && idleMs >= STATIC_FRAME_FLUSH_IDLE_MS) {
                val currentBytes = pesFrameBuf.toByteArray()
                val summary = parseNalSummary(currentBytes)
                if (summary.hasSlice) {
                    pesFrameBuf.reset()
                    frameToDispatch = currentBytes
                } else {
                    frameToDispatch = null
                }
            } else {
                frameToDispatch = null
            }
        }
        frameToDispatch?.let { frameBytes ->
            dispatchReadyVideoFrame(frameBytes)
        }
    }

    internal fun dispatchReadyVideoFrame(rawFrameBytes: ByteArray): Boolean {
        // CarWith 4.x 的“裸包”不是 Annex-B：载荷是一串 [长度前缀][NAL]，没有 00 00 00 01。
        // 先按几种常见长度前缀试转成 Annex-B，转成功再走原来的解析/解码通路。
        var frameInput = rawFrameBytes
        if (parseNalSummary(frameInput).firstStartCodeOffset < 0) {
            val converted = tryAvccToAnnexB(frameInput)
            if (converted == null) {
                if (rawNoStartCodeLogged < 5) {
                    rawNoStartCodeLogged++
                    val headHex = frameInput.take(16).joinToString(" ") { "%02X".format(it) }
                    onLog("WFD Sink[ch=$channelId] raw frame without start code, AVCC probe failed (${frameInput.size}B, head=[$headHex])")
                }
                return false
            }
            frameInput = converted
        }
        val rawSummary = parseNalSummary(frameInput)
        val scOff = rawSummary.firstStartCodeOffset
        if (scOff < 0) {
            return false
        }
        val frameBytes = if (scOff > 0) {
            frameInput.copyOfRange(scOff, frameInput.size)
        } else {
            frameInput
        }
        val summary = if (scOff > 0) parseNalSummary(frameBytes) else rawSummary
        if (summary.spsBytes != null) cachedSps = summary.spsBytes
        if (summary.ppsBytes != null) cachedPps = summary.ppsBytes
        if (summary.spsPpsBytes != null) cachedSpsPps = summary.spsPpsBytes

        if (waitingForIdr) {
            if (waitingForIdrSinceMs == 0L) {
                waitingForIdrSinceMs = System.currentTimeMillis()
            }
            if (!summary.hasIdr) {
                // Strictly drop non-IDR frames until a genuine IDR keyframe arrives — never feed
                // unreferenced P-frames into a fresh/reset hardware decoder.
                pFramesSkippedWaitingForIdr++
                if (pFramesSkippedWaitingForIdr == 1 || pFramesSkippedWaitingForIdr % 30 == 0) {
                    val headHex = frameBytes.take(12).joinToString(" ") { "%02X".format(it) }
                    onLog("WFD Sink[ch=$channelId] Waiting for IDR (skipped $pFramesSkippedWaitingForIdr P-frames, len=${frameBytes.size}B, sps=${summary.hasSps}, head=[$headHex]) -> requesting IDR")
                }
                requestIdrFrameThrottled()
                return false
            }
            val skipped = pFramesSkippedWaitingForIdr
            waitingForIdr = false
            waitingForIdrSinceMs = 0L
            pFramesSkippedWaitingForIdr = 0
            onLog("WFD Sink[ch=$channelId] IDR Keyframe acquired after $skipped skipped frames (${frameBytes.size}B, sps=${summary.hasSps}) -> enqueueing")
        } else {
            pFramesSkippedWaitingForIdr = 0
        }

        framesDecoded++
        if (summary.hasIdr || framesDecoded <= 5L || framesDecoded % 60L == 0L) {
            val headHex = frameBytes.take(16).joinToString(" ") { "%02X".format(it) }
            onLog("WFD Sink[ch=$channelId] AU #$framesDecoded (${frameBytes.size}B, idr=${summary.hasIdr}, sps=${summary.hasSps}, rendered=$framesRendered) head=[$headHex]")
        }
        val toFeed = if (summary.hasIdr && !summary.hasSps && cachedSpsPps != null) {
            val spsPps = cachedSpsPps!!
            val combined = ByteArray(spsPps.size + frameBytes.size)
            System.arraycopy(spsPps, 0, combined, 0, spsPps.size)
            System.arraycopy(frameBytes, 0, combined, spsPps.size, frameBytes.size)
            combined
        } else {
            frameBytes
        }

        val item = QueuedVideoFrame(data = toFeed, isIdr = summary.hasIdr)
        if (!decodeQueue.offer(item)) {
            // Decoder fell behind: drop queued stale frames and recover cleanly on next IDR
            decodeQueue.clear()
            if (summary.hasIdr) {
                decodeQueue.offer(item)
            } else {
                waitingForIdr = true
                requestIdrFrameThrottled()
                return false
            }
        }
        return true
    }

    private fun runDecoderLoop() {
        while (running.get()) {
            val frame = try {
                // Keep idle poll tight (4ms instead of 30ms) so newly decoded Venus frames
                // are drained to the Surface immediately without 30ms frame-pacing jitter.
                decodeQueue.poll(4L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (!running.get()) break
                continue
            }
            if (frame != null) {
                feedDecoder(frame)
            } else {
                drainPendingOutputs()
            }
        }
    }

    private fun drainPendingOutputs() {
        var newSize: Pair<Int, Int>? = null
        var needRepairIdr = false
        synchronized(codecLock) {
            val mc = codec ?: return
            try {
                newSize = drainDecoderOutputsLocked(mc)
                if (keyframeRepairTracker.awaitingOutput &&
                    lastIdrFedMs > 0L &&
                    System.currentTimeMillis() - lastIdrFedMs >= IDR_REPAIR_STALL_MS
                ) {
                    lastIdrFedMs = System.currentTimeMillis()
                    needRepairIdr = true
                }
            } catch (_: Throwable) {
            }
        }
        newSize?.let { (vw, vh) -> onVideoSizeChanged(vw, vh) }
        if (needRepairIdr) {
            onLog("WFD Sink[ch=$channelId] IDR fed but no repair output after ${IDR_REPAIR_STALL_MS}ms -> requesting fresh IDR")
            requestIdrFrameThrottled()
        }
    }

    private fun buildDecoderFormat(
        codecW: Int,
        codecH: Int,
        targetFps: Int,
        maxInputSize: Int,
        operatingRate: Int,
        lowLatencyHints: Boolean,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, codecW, codecH).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
            if (lowLatencyHints) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            }
            cachedSps?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            cachedPps?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
        }
    }

    private fun initCodecLocked(targetSurface: Surface, w: Int, h: Int) {
        val isClusterLowBw = channelId == 2 && lowBandwidthClusterProvider()
        // 中控按真实屏幕尺寸（attachSurface 传入的 TextureView 尺寸，1920x720 宽屏车机就是 1920x720）
        // 配置解码器；手机 H.264 码流本身自带 SPS，这里只是给解码器一个准确的初始尺寸。
        val codecW = if (isClusterLowBw) 1280 else if (w in 1280..3840) w else 1920
        val codecH = if (isClusterLowBw) 480 else if (h in 480..2160) h else 1080
        val maxInputSize = if (isClusterLowBw) 512 * 1024 else 2 * 1024 * 1024
        val targetFps = primaryFpsProvider().coerceIn(30, 60)
        // Avoid Short.MAX_VALUE (32767) which exhausts MSM8996 Venus VDEC concurrent budget and
        // causes ch=2 to fail with 0xfffffff4 (ENOMEM) while ch=1 is active.
        val operatingRate = if (isClusterLowBw) targetFps else (targetFps * 2).coerceAtMost(120)
        val attempts = listOf(
            Triple("hw-lowlat", null as String?, true),
            Triple("hw-std", null as String?, false),
            Triple("sw-fallback", "OMX.google.h264.decoder", false),
        )
        for ((tier, codecName, useLowLatencyHints) in attempts) {
            var mc: MediaCodec? = null
            try {
                val format = buildDecoderFormat(codecW, codecH, targetFps, maxInputSize, operatingRate, useLowLatencyHints)
                mc = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }
                mc.configure(format, targetSurface, null, 0)
                mc.start()
                codec = mc
                framesRendered = 0L
                waitingForIdr = true
                waitingForIdrSinceMs = System.currentTimeMillis()
                frameReleasePacer.reset()
                keyframeRepairTracker.reset()
                lastIdrFedMs = 0L
                onLog(
                    "WFD Sink[ch=$channelId] MediaCodec H.264 ready (tier=$tier, ${codecW}x${codecH}, " +
                        "fps=$targetFps, opRate=$operatingRate, lowLat=$useLowLatencyHints, csd=${cachedSps != null && cachedPps != null}, surface=$targetSurface)",
                )
                return
            } catch (t: Throwable) {
                try {
                    mc?.release()
                } catch (_: Throwable) {
                }
                if (tier != "sw-fallback") {
                    onLog("WFD Sink[ch=$channelId] MediaCodec $tier init failed (${t.message}) -> trying next tier")
                } else {
                    onLog("WFD Sink[ch=$channelId] MediaCodec init failed (all tiers): ${t.message}")
                    releaseCodecLocked()
                }
            }
        }
    }

    /** Returns updated (width, height) if output format changed, so callback runs outside codecLock. */
    private fun drainDecoderOutputsLocked(mc: MediaCodec): Pair<Int, Int>? {
        var reportedSize: Pair<Int, Int>? = null
        val info = outputBufferInfo
        val timeoutUs = when {
            framesRendered < 3L -> 5_000L
            decodeQueue.isEmpty() -> 2_000L
            else -> 0L
        }
        var outIdx = mc.dequeueOutputBuffer(info, timeoutUs)
        while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
            when (outIdx) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val fmt = mc.outputFormat
                        val vw = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                        } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                            fmt.getInteger(MediaFormat.KEY_WIDTH)
                        } else 1920
                        val vh = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                        } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                            fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        } else 1080
                        onLog("WFD Sink[ch=$channelId] MediaCodec output format: ${vw}x${vh}")
                        reportedSize = vw to vh
                    } catch (t: Throwable) {
                        onLog("WFD Sink[ch=$channelId] MediaCodec output format error: ${t.message}")
                    }
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    onLog("WFD Sink[ch=$channelId] MediaCodec output buffers changed")
                }
                else -> {
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (isConfig) {
                        mc.releaseOutputBuffer(outIdx, false)
                    } else {
                        val mustShow = framesRendered == 0L || keyframeRepairTracker.awaitingOutput
                        val backlogCatchup = !mustShow && decodeQueue.size >= OUTPUT_CATCHUP_QUEUE_THRESHOLD
                        if (backlogCatchup) {
                            // Drop already-decoded frame to catch up without breaking H.264 reference chain
                            mc.releaseOutputBuffer(outIdx, false)
                            outputDroppedCount++
                        } else {
                            val renderTsNs = frameReleasePacer.schedule(System.nanoTime())
                            if (renderTsNs != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                // releaseOutputBuffer(index, renderTimestampNs) 是 API 21 才有
                                mc.releaseOutputBuffer(outIdx, renderTsNs)
                                onFrameReleasedForDisplay(info)
                            } else if (mustShow || renderTsNs != null) {
                                mc.releaseOutputBuffer(outIdx, true)
                                onFrameReleasedForDisplay(info)
                            } else {
                                // Surface already has >2 VSync intervals scheduled: shed decoded frame cleanly
                                mc.releaseOutputBuffer(outIdx, false)
                                outputDroppedCount++
                            }
                        }
                    }
                }
            }
            outIdx = mc.dequeueOutputBuffer(info, 0L)
        }
        return reportedSize
    }

    private fun onFrameReleasedForDisplay(info: MediaCodec.BufferInfo) {
        framesRendered++
        val repaired = keyframeRepairTracker.onFrameRendered(info.presentationTimeUs)
        if (repaired) {
            lastIdrFedMs = 0L
            onLog("WFD Sink[ch=$channelId] IDR repair confirmed at output (frame #$framesRendered, pts=${info.presentationTimeUs})")
        }
        if (framesRendered <= 10L || framesRendered % 60L == 0L) {
            onLog(
                "WFD Sink[ch=$channelId] rendered frame #$framesRendered to surface " +
                    "(size=${info.size}, pts=${info.presentationTimeUs}, shedOut=$outputDroppedCount)",
            )
        }
    }

    private fun feedDecoder(frame: QueuedVideoFrame) {
        val data = frame.data
        if (data.isEmpty()) return
        var needIdr = false
        var newSize: Pair<Int, Int>? = null
        synchronized(codecLock) {
            var mc = codec
            if (mc == null) {
                val s = surface
                val now = System.currentTimeMillis()
                if (s != null && s.isValid && running.get() && width > 0 && height > 0 && (now - lastCodecInitAttemptTime > 1000L)) {
                    lastCodecInitAttemptTime = now
                    onLog("WFD Sink[ch=$channelId] Codec uninitialized, auto-recovering with surface=$s (${width}x${height})")
                    initCodecLocked(s, width, height)
                    mc = codec
                    if (mc != null && !frame.isIdr) {
                        waitingForIdr = true
                        needIdr = true
                    }
                }
            }
            val activeCodec = mc ?: return
            if (needIdr) {
                // Newly initialized codec must start from an IDR keyframe
                return@synchronized
            }
            try {
                drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                val myEpoch = surfaceEpoch.get()
                var inIdx = -1
                for (attempt in 0 until VideoFeedQueuePolicy.INPUT_DEQUEUE_RETRY_COUNT) {
                    if (!running.get() || surfaceEpoch.get() != myEpoch) break
                    inIdx = activeCodec.dequeueInputBuffer(VideoFeedQueuePolicy.INPUT_DEQUEUE_STEP_US)
                    if (inIdx >= 0) break
                    drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                }
                if (surfaceEpoch.get() != myEpoch) {
                    return@synchronized
                }
                if (inIdx >= 0) {
                    // getInputBuffer 是 API 21 才有；4.x 由 PlatformCompat 退回 getInputBuffers()[i]。
                    val inBuf: ByteBuffer? = io.github.gcbond.openhc.platform.compat.PlatformCompat
                        .inputBuffer(activeCodec, inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        if (data.size > inBuf.remaining()) {
                            onLog("WFD Sink[ch=$channelId] AU size ${data.size} > input buffer capacity ${inBuf.remaining()}! Waiting for next IDR.")
                            waitingForIdr = true
                            needIdr = true
                        } else {
                            inBuf.put(data, 0, data.size)
                            val flags = when {
                                frame.isConfigOnly -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                frame.isIdr -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                                else -> 0
                            }
                            val ptsUs = System.nanoTime() / 1000L
                            if (frame.isIdr) {
                                keyframeRepairTracker.onKeyframeFed(ptsUs)
                                lastIdrFedMs = System.currentTimeMillis()
                            }
                            activeCodec.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
                        }
                    }
                } else {
                    onLog("WFD Sink[ch=$channelId] dequeueInputBuffer timed out (<0: $inIdx) -> requesting IDR")
                    waitingForIdr = true
                    needIdr = true
                }
                drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                if (!needIdr && keyframeRepairTracker.awaitingOutput &&
                    lastIdrFedMs > 0L &&
                    System.currentTimeMillis() - lastIdrFedMs >= IDR_REPAIR_STALL_MS
                ) {
                    lastIdrFedMs = System.currentTimeMillis()
                    onLog("WFD Sink[ch=$channelId] IDR fed but no repair output after ${IDR_REPAIR_STALL_MS}ms -> requesting fresh IDR")
                    needIdr = true
                }
            } catch (t: Throwable) {
                onLog("WFD Sink[ch=$channelId] MediaCodec feed error: ${t.message} -> resetting codec")
                releaseCodecLocked()
                waitingForIdr = true
                needIdr = true
            }
        }
        newSize?.let { (vw, vh) -> onVideoSizeChanged(vw, vh) }
        if (needIdr) {
            requestIdrFrameThrottled()
        }
    }

    private fun releaseCodecLocked() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Throwable) {
        } finally {
            codec = null
            framesRendered = 0L
            frameReleasePacer.reset()
            keyframeRepairTracker.reset()
            lastIdrFedMs = 0L
        }
    }

    companion object {
        private const val VIDEO_PAYLOAD_TYPE = 97
        private const val OUTPUT_CATCHUP_QUEUE_THRESHOLD = 4
        private const val IDR_REPAIR_STALL_MS = 1200L
        private val CARWITH4_KEYS = arrayOf(
            "wfd_av_raw_packet",
            "wfd_av_usexdp",
            "support_single_rtp",
            "support_rtplite",
        )
        private const val STATIC_FRAME_FLUSH_IDLE_MS = 180L
        private const val MAX_AUDIO_PES_BYTES = 256 * 1024

        /**
         * Timeout-safe RFC 4571 TCP-RTP frame reader (2-byte big-endian length prefix + payload).
         * Preserves partial header/payload reads across `SocketTimeoutException` so the stream
         * never loses framing synchronization.
         *
         * @return payload length (`> 0`), `0` on clean EOF/stop, or `-1` on invalid frame length.
         */
        internal fun readTcpRtpFrame(
            input: java.io.InputStream,
            lenHdr: ByteArray,
            buf: ByteArray,
            isRunning: () -> Boolean,
            onIdleTimeout: () -> Unit,
        ): Int {
            var hdrRead = 0
            while (hdrRead < 2 && isRunning()) {
                try {
                    val n = input.read(lenHdr, hdrRead, 2 - hdrRead)
                    if (n < 0) return 0
                    hdrRead += n
                } catch (_: java.net.SocketTimeoutException) {
                    if (hdrRead == 0) onIdleTimeout()
                }
            }
            if (hdrRead != 2) return 0
            val len = ((lenHdr[0].toInt() and 0xFF) shl 8) or (lenHdr[1].toInt() and 0xFF)
            if (len <= 0 || len > buf.size) return -1
            var read = 0
            while (read < len && isRunning()) {
                try {
                    val n = input.read(buf, read, len - read)
                    if (n < 0) return 0
                    read += n
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
            }
            return if (read == len) len else 0
        }
    }
}
