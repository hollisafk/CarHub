package com.carhub.easyconn

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 亿连镜像阶段的 WFD 控制端（车机 = sink，主动拨手机）。
 *
 * 依据：手机对接收到 mirrorRequest 的应答是 16B `cmd=0x00010080`（`10 00 00 80 ... 00 00 00 80`），
 * 之后真车机日志里才出现 `openMirrorConnection ... EC_TRANSPORT_ANDROID_WIFI`。
 * 先把 M1(OPTIONS)/M3(GET_PARAMETER) 发出去，把手机的 RTSP 应答原样记下来，
 * 不猜参数、按应答再补 SETUP。
 */
class CarbitMirrorClient(
    private val phoneIp: String,
    private val onLog: (String) -> Unit,
) {
    companion object {
        private const val RTSP_PORT = 7236
    }

    @Volatile
    private var running = false

    fun start() = thread(name = "CarbitWfdClient", isDaemon = true) {
        running = true
        // 亿连镜像是 P2P 网内的事：手机必须先进我们的 P2P 组（192.168.49.x），
        // 而它的 WFD 服务只听在 p2p 地址上——所以每隔 1.5s 刷一次 arp 里的 p2p 对端再拨。
        val tried = HashSet<String>()
        var round = 0
        while (running && round < 24) {
            round++
            val targets = LinkedHashSet<String>()
            p2pPeers().forEach { targets.add(it) }
            if (targets.isEmpty()) targets.add(phoneIp)
            for (ip in targets) {
                if (!tried.add("$ip:${round / 6}")) continue
                tryDial(ip)
            }
            Thread.sleep(1500)
        }
        onLog("[Carbit/WFD] 拨号循环结束（共 $round 轮）")
    }

    /** 从 /proc/net/arp 里挑出 p2p 网段的对端（排除本机 192.168.49.1） */
    private fun p2pPeers(): List<String> = runCatching {
        java.io.File("/proc/net/arp").readLines().drop(1).mapNotNull { line ->
            val cols = line.trim().split(Regex("\\s+"))
            val ip = cols.getOrNull(0) ?: return@mapNotNull null
            val flags = cols.getOrNull(2) ?: ""
            val dev = cols.getOrNull(5) ?: ""
            if (ip.startsWith("192.168.49.") && ip != "192.168.49.1" && flags != "0x0" && dev == "p2p0") ip else null
        }
    }.getOrDefault(emptyList())

    private fun tryDial(phoneIp: String) {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(phoneIp, RTSP_PORT), 1500)
            onLog("[Carbit/WFD] 已连上 $phoneIp:$RTSP_PORT（对端当 WFD 源）")
            s.tcpNoDelay = true
            runCatching { s.soTimeout = 4000 }
            val out: OutputStream = s.getOutputStream()
            val input: InputStream = s.getInputStream()
            send(out, "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n")
            pump(input, "M1 应答")
            send(out, "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\nContent-Type: text/parameters\r\nContent-Length: 0\r\n\r\n")
            pump(input, "M3 应答")
            pump(input, "后续")
        } catch (t: Throwable) {
            // 端口没开是常态（手机还没进组），只在首次和每 6 轮报一次，避免刷屏
            runCatching { s.close() }
        }
    }

    private fun send(out: OutputStream, text: String) {
        out.write(text.toByteArray())
        out.flush()
        onLog("[Carbit/WFD] >> ${text.replace("\r\n", " | ").trim()}")
    }

    private fun pump(input: InputStream, tag: String) {
        val buf = ByteArray(4096)
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + 4000
        while (System.currentTimeMillis() < end) {
            val n = try {
                input.read(buf)
            } catch (t: Throwable) {
                break
            }
            if (n <= 0) break
            sb.append(String(buf, 0, n, Charsets.UTF_8))
            val text = sb.toString()
            if (text.contains("\r\n\r\n")) {
                onLog("[Carbit/WFD] << $tag\n$text")
                sb.setLength(0)
                return
            }
        }
        if (sb.isNotEmpty()) onLog("[Carbit/WFD] << $tag（不完整）$sb")
    }
}
