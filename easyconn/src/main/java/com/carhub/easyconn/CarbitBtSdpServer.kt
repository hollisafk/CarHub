package com.carhub.easyconn

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 亿连(CarbitLink) 扫码连接里的「蓝牙握手」服务端。
 *
 * 反编译依据（`net.easyconn.carman` 亿连助手，classes9）：
 *  - `SdpBluetoothUtil`（`sdk_communication/SDP/l`）先用
 *    `device.createRfcommSocketToServiceRecord(UUID 9f03b326-5d75-46f1-9a39-b71f144d1d97)`
 *    主动连**车机**（所以 UUID 这条 SDP 记录必须由车机发布），
 *  - 连上后依次发两条指令、各等一条应答：
 *      1) `0x00080000`（EBT_CONN_TYPE_P2C）→ 期望应答 cmd = 0x00080001；
 *      2) `0x00080030` → 期望应答 cmd = 0x00080031，正文是车机的 Wi-Fi Direct 信息，
 *         手机解析成 `carNetDeviceInfo`（name/mac…），再用 `WifiDirectScanner`
 *         按 name 匹配扫描到的 P2P peer 后 `connectToDevice` 自动入组。
 *  - 手机侧前置门槛（`connectToBtAndGetWifiDirectInfo`）：蓝牙开、有 BLUETOOTH_CONNECT 权限、
 *    且自身 A2DP 或 HEADSET（HFP）profile 处于 CONNECTED，目标设备必须已配对（bondState=12）。
 *
 * 帧头沿用 `sdk_communication/j` 的 16 字节结构，只是 cmd 是完整 32 位：
 *   [0..3] cmd(LE) | [4..7] 整帧长(LE) | [8..11] cmd XOR 整帧长(LE) | [12..15] 0，载荷明文 JSON。
 */
class CarbitBtSdpServer(
    private val onLog: (String) -> Unit,
    private val p2pInfo: () -> P2pGroupInfo?,
    private val sessionPort: () -> Int,
    private val huid: () -> String = { "" },
) {
    companion object {
        /** 亿连车机侧 SDP 记录 UUID（手机端 createRfcommSocketToServiceRecord 用的就是它） */
        val SERVICE_UUID: UUID = UUID.fromString("9f03b326-5d75-46f1-9a39-b71f144d1d97")
        const val SERVICE_NAME = "EasyConn"
        const val CMD_CONN_TYPE = 0x00080000
        const val CMD_RESP_CONN_TYPE = 0x00080001
        const val CMD_NET_INFO = 0x00080030
        const val CMD_RESP_NET_INFO = 0x00080031
        private const val HEADER = 16
        private const val MAX_FRAME = 64 * 1024
    }

    @Volatile private var running = false
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (running) return
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (t: Throwable) {
            null
        }
        if (adapter == null) {
            onLog("[Carbit/BT] 没有蓝牙适配器，跳过蓝牙握手服务")
            return
        }
        if (!adapter.isEnabled) {
            onLog("[Carbit/BT] 蓝牙未开启，跳过蓝牙握手服务")
            return
        }
        running = true
        val t = Thread({
            try {
                val ss = try {
                    adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                } catch (se: SecurityException) {
                    onLog("[Carbit/BT] 无 BLUETOOTH_CONNECT 权限，无法发布 SDP：${se.message}")
                    return@Thread
                }
                serverSocket = ss
                onLog("[Carbit/BT] SDP 已发布 name=$SERVICE_NAME uuid=$SERVICE_UUID")
                while (running) {
                    val socket = try {
                        ss.accept()
                    } catch (t: Throwable) {
                        if (running) onLog("[Carbit/BT] accept 结束：${t.javaClass.simpleName}: ${t.message}")
                        break
                    }
                    onLog("[Carbit/BT] 手机已连上 RFCOMM：${safeRemote(socket)}")
                    Thread({ handle(socket) }, "CarbitBtSession").apply { isDaemon = true }.start()
                }
            } catch (t: Throwable) {
                onLog("[Carbit/BT] 启动异常 ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "CarbitBtAccept")
        t.isDaemon = true
        acceptThread = t
        t.start()
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        acceptThread = null
    }

    fun isRunning(): Boolean = running

    private fun safeRemote(socket: BluetoothSocket): String = try {
        socket.remoteDevice?.address ?: "?"
    } catch (t: Throwable) {
        "?"
    }

    private fun handle(socket: BluetoothSocket) {
        val input: InputStream
        val output: OutputStream
        try {
            input = socket.inputStream
            output = socket.outputStream
        } catch (t: Throwable) {
            onLog("[Carbit/BT] 取流失败 ${t.javaClass.simpleName}: ${t.message}")
            try { socket.close() } catch (_: Throwable) {}
            return
        }
        try {
            while (running) {
                val head = ByteArray(HEADER)
                if (!readFully(input, head)) {
                    onLog("[Carbit/BT] 对端关闭")
                    break
                }
                val cmd = readIntLE(head, 0)
                val total = readIntLE(head, 4)
                val sum = readIntLE(head, 8)
                val body = if (total > HEADER) {
                    val b = ByteArray(total - HEADER)
                    if (!readFully(input, b)) {
                        onLog("[Carbit/BT] 载荷被截断，期望 $total 字节")
                        break
                    }
                    b
                } else {
                    ByteArray(0)
                }
                val text = String(body, Charsets.UTF_8)
                onLog(
                    "[Carbit/BT] 收到 cmd=0x%08X len=%d sum=%s text=%s"
                        .format(cmd, total, if (sum == (cmd xor total)) "ok" else "bad", text.take(400))
                )
                when (cmd) {
                    CMD_CONN_TYPE -> {
                        reply(output, CMD_RESP_CONN_TYPE, "{\"status\":true}")
                    }
                    CMD_NET_INFO -> {
                        reply(output, CMD_RESP_NET_INFO, netInfoJson())
                    }
                    else -> {
                        // 未知指令：按 +1 规则回一条带 status 的应答，便于观察手机下一步
                        reply(output, cmd + 1, "{\"status\":true}")
                    }
                }
            }
        } catch (t: Throwable) {
            onLog("[Carbit/BT] 会话异常 ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { socket.close() } catch (_: Throwable) {}
            onLog("[Carbit/BT] 会话结束")
        }
    }

    /**
     * 车机 Wi-Fi Direct 信息。手机拿到后按 `name` 去匹配扫到的 P2P peer 再自动 connect，
     * 所以 `name` 必须是本机 P2P 读回名（与二维码 `name` 一致）。
     */
    private fun netInfoJson(): String {
        val info = try {
            p2pInfo()
        } catch (t: Throwable) {
            null
        }
        val name = info?.deviceName ?: ""
        val ssid = info?.ssid ?: ""
        val psk = info?.passphrase ?: ""
        val ip = info?.goIp ?: ""
        val port = try { sessionPort() } catch (t: Throwable) { 10930 }
        val btMac = try { BluetoothAdapter.getDefaultAdapter()?.address ?: "" } catch (t: Throwable) { "" }
        val mac = btMac
        val hu = try { huid() } catch (t: Throwable) { "" }
        val channel = "80010000"
        // 手机端解析入口：SdpBluetoothUtil.s(ctx, device, json)
        //  - status 必须是整数 1（optInt，boolean true 会拿到 -100 直接 return）
        //  - carNetDeviceInfo 交给 CarNetDeviceInfo.convert（ssid/pwd/auth/mac/name/mode）
        //  - packagename 用来过 MDNSClient.canBuildNetwork：必须是手机自身包名的前缀，
        //    命中后手机自动 ClientVerify.agree(HUName, HUID)，把本车机写进 HUID 白名单
        return "{" +
            "\"status\":1," +
            "\"carNetDeviceInfo\":{" +
            "\"ssid\":\"$ssid\"," +
            "\"pwd\":\"$psk\"," +
            "\"auth\":\"\"," +
            "\"mac\":\"$mac\"," +
            "\"name\":\"$name\"," +
            "\"mode\":2" +
            "}," +
            "\"packagename\":\"net.easyconn.carman\"," +
            "\"flavor\":3," +
            "\"channel\":\"$channel\"," +
            "\"HUID\":\"$hu\"," +
            "\"HUName\":\"$name\"," +
            "\"name\":\"$name\"," +
            "\"deviceName\":\"$name\"," +
            "\"ssid\":\"$ssid\"," +
            "\"pwd\":\"$psk\"," +
            "\"psk\":\"$psk\"," +
            "\"ip\":\"$ip\"," +
            "\"port\":$port," +
            "\"btMac\":\"$btMac\"" +
            "}"
    }

    private fun reply(output: OutputStream, cmd: Int, body: String) {
        val bytes = encode(cmd, body)
        try {
            output.write(bytes)
            output.flush()
            onLog("[Carbit/BT] 已回 cmd=0x%08X len=%d body=%s".format(cmd, bytes.size, body))
        } catch (t: Throwable) {
            onLog("[Carbit/BT] 回包失败 ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun encode(cmd: Int, body: String): ByteArray {
        val payload = body.toByteArray(Charsets.UTF_8)
        val total = HEADER + payload.size
        val out = ByteArray(total)
        writeIntLE(out, 0, cmd)
        writeIntLE(out, 4, total)
        writeIntLE(out, 8, cmd xor total)
        writeIntLE(out, 12, 0)
        System.arraycopy(payload, 0, out, HEADER, payload.size)
        return out
    }

    private fun writeIntLE(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = (v shr 8 and 0xFF).toByte()
        b[off + 2] = (v shr 16 and 0xFF).toByte()
        b[off + 3] = (v shr 24 and 0xFF).toByte()
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }
}
