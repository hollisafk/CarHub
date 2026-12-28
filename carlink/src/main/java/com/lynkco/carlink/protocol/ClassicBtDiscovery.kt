package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.io.InputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * 经典蓝牙（RFCOMM）握手通道 —— Android 4.1–4.4 上的「系统蓝牙」路径。
 *
 * 为什么需要它：4.1–4.4 的系统蓝牙没有 BLE 外设能力（GATT 服务端 API 18、广播器 API 21），
 * 但**经典蓝牙 RFCOMM 从 API 5 就有**，HiCar 入口在同样的老车机上正是靠 `BluetoothServerSocket`
 * 开一个 RFCOMM 监听、等手机连上来做握手。这里照同一套做法，把手上的
 * ClientInfo（手机 → 车机）/ ServerConnectionInfo（车机 → 手机）两份 JSON 换成走 RFCOMM 流：
 *
 * - 手机连上来后先发 ClientInfo（和 GATT 写入的是同一份 JSON，含 pinCodeOrAuthentication）
 * - 我们校验 PIN 语义不变，立刻把 ServerConnectionInfo（SSID/PSK/频段/端口）写回去
 * - 之后手机照常去连 Wi-Fi / 打 AUTH 端口，后面的流程与 BLE 通道完全一致
 *
 * 与 HiCar 的差别只在 UUID：HiCar 用华为自己的服务 UUID，这里用 SPP 的标准 UUID
 * （00001101-…），手机侧只要能做 SDP 查到这个服务就能连。
 *
 * 说明：这条路的可用性取决于手机端 CarWith 是否支持经典蓝牙直连，需要真机验证；
 * 5.0+ 仍走 [BleDiscoveryServer]（BLE 广播），行为不变。
 */
class ClassicBtDiscovery(
    context: Context,
    private val onLog: (String) -> Unit,
    private val onPinGenerated: (String) -> Unit,
    private val onPhoneBleConnected: (String) -> Unit,
    private val wifiInfoProvider: (phoneManufacturer: String) -> JSONObject,
    private val carNameProvider: () -> String = { "安卓手机互联" },
) : BleDiscovery {

    private val app = context.applicationContext
    private val random = SecureRandom()

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var active = false

    @Volatile
    private var pausedForSession = false

    @Volatile
    private var listening = false

    @Volatile
    private var lastPeer = ""

    @Volatile
    override var currentPin: String = generatePin()
        private set

    @Volatile
    override var lastReconnectZeroPin: Boolean = false
        private set

    @Volatile
    override var lastPhoneManufacturer: String = ""
        private set

    @Volatile
    override var lastPhoneModel: String = ""
        private set

    override val effectiveAuthPin: String
        get() = if (lastReconnectZeroPin) "000000" else currentPin

    override val advertisingRunning: Boolean
        get() = listening

    override var onUnavailable: ((String) -> Unit)? = null

    @SuppressLint("MissingPermission")
    override fun start() {
        active = true
        pausedForSession = false
        currentPin = generatePin()
        onLog("经典蓝牙通道启动：Android ${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) 无 BLE 广播，改走 RFCOMM 监听")
        onPinGenerated(currentPin)
        openServer()
    }

    @SuppressLint("MissingPermission")
    private fun openServer() {
        closeServer("reopen")
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (t: Throwable) {
            onLog("经典蓝牙: 取适配器失败 ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (adapter == null) {
            fail("系统蓝牙不可用（适配器为 null）")
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (_: Throwable) {
            false
        }
        if (!enabled) {
            fail("系统蓝牙未开启，请在车机设置里打开蓝牙")
            return
        }
        val ss = try {
            adapter.listenUsingRfcommWithServiceRecord(carNameProvider(), CLASSIC_SERVICE_UUID)
        } catch (t: Throwable) {
            onLog("经典蓝牙: 开 RFCOMM 监听失败 ${t.javaClass.simpleName}: ${t.message}")
            fail("系统蓝牙无法开 RFCOMM 监听：${t.message}")
            return
        }
        serverSocket = ss
        listening = true
        val channel = io.github.gcbond.openhc.platform.bluetooth.RfcommChannel.read(ss)
        onLog("经典蓝牙 RFCOMM 监听已开（UUID=$CLASSIC_SERVICE_UUID channel=${if (channel > 0) channel else "未知"}, pin=$currentPin）")
        val thread = Thread({ acceptLoop(ss) }, "carlink-classic-accept").apply { isDaemon = true }
        acceptThread = thread
        thread.start()
    }

    private fun fail(reason: String) {
        listening = false
        onLog("经典蓝牙不可用：$reason")
        onUnavailable?.invoke(reason)
    }

    private fun acceptLoop(ss: BluetoothServerSocket) {
        while (active && !pausedForSession && serverSocket === ss) {
            val socket = try {
                ss.accept()
            } catch (t: Throwable) {
                if (active && !pausedForSession) {
                    onLog("经典蓝牙 accept 失败: ${t.javaClass.simpleName}: ${t.message}")
                    // accept 被意外打断时稍等再开一次，避免空转。
                    SystemClock.sleep(1_000L)
                    if (active && !pausedForSession) {
                        openServer()
                    }
                }
                return
            }
            try {
                handleSocket(socket)
            } catch (t: Throwable) {
                onLog("经典蓝牙 会话异常: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleSocket(socket: BluetoothSocket) {
        val peer = try {
            socket.remoteDevice.address
        } catch (_: Throwable) {
            "unknown"
        }
        lastPeer = peer
        onLog("经典蓝牙 手机已连接（$peer），等 ClientInfo")
        val input: InputStream = socket.inputStream
        val clientInfo = readJsonObject(input) ?: run {
            onLog("经典蓝牙 没读到 ClientInfo（连接被手机关掉？）")
            return
        }
        parseClientInfo(clientInfo)
        onPhoneBleConnected(peer)
        if (!active || pausedForSession) {
            onLog("经典蓝牙 已在会话中/已停止，不回 ServerConnectionInfo")
            return
        }
        val payload = buildString {
            append(wifiInfoProvider(lastPhoneManufacturer).toString())
            append('\n')
        }.toByteArray(Charsets.UTF_8)
        try {
            socket.outputStream.write(payload)
            socket.outputStream.flush()
            onLog("经典蓝牙 ServerConnectionInfo 已下发（${payload.size}B）-> $peer")
        } catch (t: Throwable) {
            onLog("经典蓝牙 下发 ServerConnectionInfo 失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 从流里读出一段 JSON（按花括号配平），最多 8KB，读不到就返回 null。 */
    private fun readJsonObject(input: InputStream): JSONObject? {
        val buf = StringBuilder()
        var depth = 0
        var started = false
        val one = ByteArray(1)
        while (buf.length < 8192) {
            val read = try {
                input.read(one)
            } catch (_: Throwable) {
                -1
            }
            if (read <= 0) return null
            val ch = (one[0].toInt() and 0xFF).toChar()
            buf.append(ch)
            if (ch == '{') {
                depth++
                started = true
            } else if (ch == '}') {
                depth--
                if (started && depth == 0) {
                    return try {
                        JSONObject(buf.toString())
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
        return null
    }

    private fun parseClientInfo(json: JSONObject) {
        lastReconnectZeroPin = json.toString().contains("\"pinCodeOrAuthentication\":\"000000\"")
        lastPhoneManufacturer = json.optString("manufactures").ifEmpty { json.optString("manufacturer") }
        lastPhoneModel = json.optString("model")
        val pin = json.optString("pinCodeOrAuthentication")
        onLog(
            "经典蓝牙 ClientInfo from ${lastPhoneManufacturer.ifEmpty { "-" }}/" +
                "${lastPhoneModel.ifEmpty { "-" }} pin=${if (pin.isEmpty()) "-" else pin}",
        )
    }

    override fun stop() {
        active = false
        closeServer("stop")
        onLog("经典蓝牙通道已停止")
    }

    override fun pauseForActiveSession() {
        pausedForSession = true
        closeServer("pause")
        onLog("经典蓝牙通道暂停（会话中不再收新连接）")
    }

    override fun resumeAfterSession() {
        pausedForSession = false
        if (active) {
            onLog("经典蓝牙通道恢复监听")
            openServer()
        }
    }

    override fun restartAdvertise(regeneratePin: Boolean) {
        if (!active) return
        if (regeneratePin) {
            currentPin = generatePin()
            onPinGenerated(currentPin)
        }
        onLog("经典蓝牙重开监听（regeneratePin=$regeneratePin pin=$currentPin）")
        openServer()
    }

    override fun diagnosticSnapshot(): String = buildString {
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (_: Throwable) {
            null
        }
        appendLine("通道=经典蓝牙(RFCOMM) listening=$listening active=$active paused=$pausedForSession")
        appendLine("uuid=$CLASSIC_SERVICE_UUID pin=$currentPin effectivePin=$effectiveAuthPin reconnectZero=$lastReconnectZeroPin")
        appendLine("adapter=${if (adapter == null) "null" else "enabled=${adapter.isEnabled} state=${adapter.state} name=${adapter.name}"}")
        appendLine("lastPeer=$lastPeer lastPhone=${lastPhoneManufacturer}/${lastPhoneModel}")
    }

    @SuppressLint("MissingPermission")
    private fun closeServer(reason: String) {
        val ss = serverSocket
        serverSocket = null
        listening = false
        acceptThread = null
        if (ss != null) {
            try {
                ss.close()
                onLog("经典蓝牙 RFCOMM 监听已关（$reason）")
            } catch (_: Throwable) {
            }
        }
    }

    private fun generatePin(): String = "%06d".format(random.nextInt(1_000_000))

    companion object {
        /** 标准 SPP 服务 UUID：手机端做 SDP 查这个服务就能连上来（同 HiCar 用固定 UUID 的做法）。 */
        val CLASSIC_SERVICE_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
