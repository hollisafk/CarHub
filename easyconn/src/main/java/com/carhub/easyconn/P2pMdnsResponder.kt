package com.carhub.easyconn

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * 在 P2P 网卡上以 mDNS 主动公告「亿连车机」，把手机会话锁到 P2P 通路。
 *
 * 背景（2026-12-29 实测）：NsdManager 发布的 A 记录绑在默认网络（wlan0），
 * 手机拿到的永远是 192.168.1.x。于是它虽然被 GO 拉进了 P2P 组，却仍在 LAN 上建
 * ECP 会话，随后认为「已连接」而在 28 秒左右把 P2P 组拆掉。
 *
 * 这里绕开 NsdManager，自己做原始 DNS-SD 公告：
 *   PTR  _EasyConn._tcp.local           -> EasyConn._EasyConn._tcp.local
 *   SRV  EasyConn._EasyConn._tcp.local  -> CarHub.local:10930
 *   TXT  flavor/huname/port/ip/channel/packagename/huid/ec_name
 *   A    CarHub.local                   -> <p2p 网卡地址>
 *
 * 只往 224.0.0.251:5353 发，不占 5353 监听端口，避免和系统 mdnsd 冲突。
 */
class P2pMdnsResponder(
    private val onLog: (String) -> Unit,
) {
    companion object {
        private const val GROUP = "224.0.0.251"
        private const val PORT = 5353
        private const val TTL = 120
        private const val SERVICE = "_EasyConn._tcp.local"
        private const val INSTANCE = "EasyConn.$SERVICE"
        private const val HOST = "CarHub.local"
        private const val ANNOUNCE_INTERVAL_MS = 1200L
        private const val ANNOUNCE_TIMES = 40
    }

    @Volatile private var running = false
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    private var packetBytes: ByteArray? = null

    val isRunning: Boolean get() = running

    fun start(p2pIp: String?, port: Int, carName: String, huid: String, ecName: String) {
        stop()
        if (p2pIp == null) {
            onLog("[Carbit/P2PMDNS] 没有 p2p 网卡地址，跳过公告")
            return
        }
        val withIp = HashMap<String, String>().apply {
            put("flavor", "3")
            put("huname", carName)
            put("port", port.toString())
            put("ip", p2pIp)
            put("channel", "80010000")
            put("packagename", "net.easyconn.carman")
            put("huid", huid)
            put("ec_name", ecName)
        }
        packetBytes = try {
            buildAnnounce(withIp, port, p2pIp)
        } catch (t: Throwable) {
            onLog("[Carbit/P2PMDNS] 构造报文失败 ${t.message}")
            null
        }
        val data = packetBytes ?: return
        running = true
        thread = Thread({
            var sock: MulticastSocket? = null
            try {
                sock = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port0()))
                    // 只从 p2p 网卡出去，别让公告跑到 wlan0 上
                    runCatching {
                        val nif = NetworkInterface.getByInetAddress(InetAddress.getByName(p2pIp))
                        if (nif != null) { networkInterface = nif; timeToLive = 1 }
                    }
                }
                socket = sock
                val group = InetAddress.getByName(GROUP)
                var sent = 0
                while (running && sent < ANNOUNCE_TIMES) {
                    val p = DatagramPacket(data, data.size, group, PORT)
                    runCatching { sock.send(p) }.onFailure {
                        onLog("[Carbit/P2PMDNS] 发送失败 ${it.message}")
                    }
                    sent++
                    if (sent == 1 || sent % 10 == 0) {
                        onLog("[Carbit/P2PMDNS] 已公告第 $sent 次 A=$p2pIp:$port")
                    }
                    Thread.sleep(ANNOUNCE_INTERVAL_MS)
                }
                onLog("[Carbit/P2PMDNS] 公告结束，共 $sent 次")
            } catch (t: Throwable) {
                onLog("[Carbit/P2PMDNS] 线程异常 ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { sock?.close() }
            }
        }, "Carbit-P2PMdns").apply { isDaemon = true; start() }
        onLog("[Carbit/P2PMDNS] 启动公告 A=$p2pIp:$port name=$carName")
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        thread = null
    }

    private fun port0(): Int = 0

    /** 组一个标准 mDNS 应答（QR=1, AA=1, an=4, 无 question） */
    private fun buildAnnounce(txt: Map<String, String>, port: Int, ip: String): ByteArray {
        val out = ByteArrayOutputStream(512)
        // Header
        writeShort(out, 0)          // id
        writeShort(out, 0x8400)     // flags: QR + AA
        writeShort(out, 0)          // qdcount
        writeShort(out, 4)          // ancount
        writeShort(out, 0)          // nscount
        writeShort(out, 0)          // arcount

        // 1) PTR _EasyConn._tcp.local -> EasyConn._EasyConn._tcp.local
        writeName(out, SERVICE)
        writeShort(out, 12); writeShort(out, 1) // PTR, IN
        writeInt(out, TTL)
        val ptrRdata = ByteArrayOutputStream().apply { writeName(this, INSTANCE) }.toByteArray()
        writeShort(out, ptrRdata.size); out.write(ptrRdata)

        // 2) SRV INSTANCE -> CarHub.local:port
        writeName(out, INSTANCE)
        writeShort(out, 33); writeShort(out, 1) // SRV, IN
        writeInt(out, TTL)
        val srvRdata = ByteArrayOutputStream().apply {
            writeShort(this, 0); writeShort(this, 0) // priority, weight
            writeShort(this, port)
            writeName(this, HOST)
        }.toByteArray()
        writeShort(out, srvRdata.size); out.write(srvRdata)

        // 3) TXT INSTANCE
        writeName(out, INSTANCE)
        writeShort(out, 16); writeShort(out, 1) // TXT, IN
        writeInt(out, TTL)
        val txtRdata = ByteArrayOutputStream().apply {
            for ((k, v) in txt) {
                val s = "$k=$v".toByteArray(Charsets.UTF_8)
                if (s.size > 255) continue
                write(s.size); write(s)
            }
        }.toByteArray()
        writeShort(out, txtRdata.size); out.write(txtRdata)

        // 4) A CarHub.local -> ip
        writeName(out, HOST)
        writeShort(out, 1); writeShort(out, 1) // A, IN
        writeInt(out, TTL)
        val addr = InetAddress.getByName(ip) as Inet4Address
        val raw = addr.address
        writeShort(out, 4); out.write(raw)

        return out.toByteArray()
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (label in name.split('.')) {
            val b = label.toByteArray(Charsets.UTF_8)
            if (b.isEmpty()) continue
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
    }

    private fun writeShort(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF); out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }
}
