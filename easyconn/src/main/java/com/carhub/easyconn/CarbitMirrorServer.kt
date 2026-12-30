package com.carhub.easyconn

import android.content.Context
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 亿连镜像阶段（WFD over TCP）车机侧入口。
 *
 * 真车机证据（`realcar2.log`）：启动即打印 `WFD CtrlPort: 7236`，
 * `openTransport → openMirrorConnection, openType = EC_TRANSPORT_ANDROID_WIFI`，
 * config = {width=2880, height=1800, quality=4194304, touchMode=1, screenDirection=1}。
 *
 * 现阶段不猜编码参数，先把 **7236 的 RTSP 头**和 **15550 的 RTP 首包**原样抓下来，
 * 再照真实参数逐条补齐 M1–M7/解封装，避免又一次凭猜测改。
 */
class CarbitMirrorServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    companion object {
        const val RTSP_PORT = 7236
        const val RTP_PORT = 15550
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    private var rtsp: ServerSocket? = null
    private var rtp: ServerSocket? = null

    fun start() {
        if (isRunning) return
        isRunning = true
        rtsp = runCatching { ServerSocket(RTSP_PORT) }.getOrNull()
        if (rtsp == null) {
            onLog("[Carbit/WFD] 端口 $RTSP_PORT 被占用，镜像控制口未启动")
        } else {
            onLog("[Carbit/WFD] 镜像控制口已监听 $RTSP_PORT")
            thread(name = "CarbitWfdRtsp", isDaemon = true) { acceptLoop(rtsp!!, true) }
        }
        rtp = runCatching { ServerSocket(RTP_PORT) }.getOrNull()
        if (rtp == null) {
            onLog("[Carbit/WFD] 端口 $RTP_PORT 被占用，RTP 口未启动")
        } else {
            onLog("[Carbit/WFD] RTP 口已监听 $RTP_PORT")
            thread(name = "CarbitWfdRtp", isDaemon = true) { acceptLoop(rtp!!, false) }
        }
    }

    fun stop() {
        isRunning = false
        runCatching { rtsp?.close() }
        runCatching { rtp?.close() }
        rtsp = null
        rtp = null
    }

    private fun acceptLoop(ss: ServerSocket, rtspMode: Boolean) {
        while (isRunning && !ss.isClosed) {
            val s = try {
                ss.accept()
            } catch (e: Throwable) {
                if (isRunning) onLog("[Carbit/WFD] accept 异常 ${e.message}")
                break
            }
            onLog("[Carbit/WFD] ${if (rtspMode) "RTSP" else "RTP"} 连接 <- ${s.inetAddress?.hostAddress}:${s.port}")
            thread(isDaemon = true) { if (rtspMode) handleRtsp(s) else handleRtp(s) }
        }
    }

    private fun handleRtsp(s: Socket) {
        runCatching { s.tcpNoDelay = true }
        val input = s.getInputStream()
        val out = s.getOutputStream()
        val sessionId = "1234567890"
        val sb = StringBuilder()
        var cseq = "0"
        try {
            val buf = ByteArray(4096)
            while (isRunning) {
                val n = input.read(buf)
                if (n <= 0) break
                sb.append(String(buf, 0, n, Charsets.UTF_8))
                while (true) {
                    val text = sb.toString()
                    val end = text.indexOf("\r\n\r\n")
                    if (end < 0) break
                    val req = text.substring(0, end)
                    sb.delete(0, end + 4)
                    val lines = req.split("\r\n")
                    val method = lines.firstOrNull()?.substringBefore(' ')?.trim() ?: ""
                    lines.firstOrNull { it.startsWith("CSeq:", true) }?.let { cseq = it.substringAfter(':').trim() }
                    onLog("[Carbit/WFD] << RTSP $method cseq=$cseq\n$req")
                    val extra = when (method) {
                        "OPTIONS" -> "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN\r\n"
                        "SETUP", "PLAY" -> "Session: $sessionId;timeout=30\r\n"
                        "TEARDOWN" -> ""
                        else -> "Session: $sessionId\r\n"
                    }
                    // 参数类请求是 WFD 的 M3/M4：手机在等具体能力值，先回空体让它把下一句发出来
                    out.write(("RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n$extra\r\n").toByteArray())
                    out.flush()
                }
            }
        } catch (t: Throwable) {
            onLog("[Carbit/WFD] RTSP 异常 ${t.javaClass.simpleName}: ${t.message}")
        }
        runCatching { s.close() }
        onLog("[Carbit/WFD] RTSP 断开")
    }

    private fun handleRtp(s: Socket) {
        var total = 0L
        var packets = 0
        try {
            val buf = ByteArray(65536)
            while (isRunning) {
                val n = s.getInputStream().read(buf)
                if (n <= 0) break
                if (packets < 6) {
                    onLog("[Carbit/WFD] << RTP #$packets len=$n ${buf.copyOf(n).take(32).joinToString("") { "%02x".format(it) }}")
                }
                total += n
                packets++
            }
        } catch (t: Throwable) {
            onLog("[Carbit/WFD] RTP 异常 ${t.message}")
        }
        onLog("[Carbit/WFD] RTP 断开，共 $packets 包 / $total 字节")
        runCatching { s.close() }
    }
}
