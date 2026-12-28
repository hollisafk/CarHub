package com.lynkco.carlink.protocol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.platform.usbbt.UsbBtBleEndpoint
import io.github.gcbond.openhc.platform.usbbt.UsbBtController
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongle
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongles
import io.github.gcbond.openhc.platform.usbbt.UsbBtPermission
import org.json.JSONObject
import java.security.SecureRandom

/**
 * 外置 USB 蓝牙（dongle）上的 ICCOA 广播 + GATT 服务端。
 *
 * 与系统蓝牙那条路（[BleDiscoveryServer]）对外行为一致：同样的广播字节、同样的配对码节奏、
 * 同样的 60 秒刷新节拍；差别只在于底层——广播与 GATT 都长在 USB dongle 自己那颗控制器上，
 * 不经过车机的系统蓝牙服务。
 *
 * 为什么需要它：车机系统蓝牙是厂商私有的，应用层能不能广播、能不能被搜到全看厂商心情；
 * 插一个 dongle，广播地址、服务表、连接全在自己手里。
 *
 * 线程：[start] 会去找设备、要权限、跑 HCI 初始化（十几秒），全程在后台线程，回调回主线程。
 */
class DongleBleDiscovery(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onPinGenerated: (String) -> Unit,
    private val onPhoneBleConnected: (String) -> Unit,
    private val wifiInfoProvider: (phoneManufacturer: String) -> JSONObject,
    private val carNameProvider: () -> String,
    private val protocolCompat10Provider: () -> Boolean,
) : BleDiscovery {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    @Volatile
    private var endpoint: UsbBtBleEndpoint? = null

    @Volatile
    private var profile: CarlinkGattProfile? = null

    @Volatile
    private var active = false

    @Volatile
    private var pausedForSession = false

    @Volatile
    private var isAdvertising = false

    @Volatile
    private var lastAdvertiseStartAt = 0L

    @Volatile
    private var serialByte: Int = 1

    @Volatile
    private var statusText: String = "未启用"

    @Volatile
    override var currentPin: String = generatePin()
        private set

    @Volatile
    override var lastReconnectZeroPin: Boolean = false
        private set

    override val lastPhoneManufacturer: String
        get() = profile?.lastPhoneManufacturer ?: ""

    override val lastPhoneModel: String
        get() = profile?.lastPhoneModel ?: ""

    override val effectiveAuthPin: String
        get() = if (lastReconnectZeroPin) "000000" else currentPin

    override val advertisingRunning: Boolean
        get() = isAdvertising

    /** 起不来时通知路由层退回系统蓝牙。 */
    @Volatile
    override var onUnavailable: ((String) -> Unit)? = null

    private val watchdog = Runnable {
        if (!active || pausedForSession) return@Runnable
        onLog("BLE(dongle) Watchdog：60 秒重开广播（新 serial=${(serialByte + 1) and 0xFF}，配对码不变）")
        restartAdvertise(regeneratePin = false)
    }

    override fun start() {
        active = true
        pausedForSession = false
        currentPin = generatePin()
        onPinGenerated(currentPin)
        onLog("BLE(dongle) start：active=true pin=$currentPin")
        ensureEndpoint { ok ->
            if (!active) return@ensureEndpoint
            if (!ok) {
                // 起不来（没插 dongle / 没权限 / claim 失败）：把 active 收回来，并请路由层退回系统蓝牙。
                active = false
                val reason = statusText
                mainHandler.post { onUnavailable?.invoke(reason) }
                return@ensureEndpoint
            }
            startAdvertiseInternal()
            scheduleWatchdog()
            mainHandler.postDelayed({
                if (active && !pausedForSession && !isAdvertising) {
                    onLog("BLE(dongle) 启动后没广播起来 -> 重试")
                    startAdvertiseInternal()
                }
            }, 1500L)
        }
    }

    override fun stop() {
        active = false
        onLog("BLE(dongle) stop")
        mainHandler.removeCallbacks(watchdog)
        isAdvertising = false
        val ep = endpoint
        endpoint = null
        profile = null
        Thread({
            runCatching { ep?.stop() }
        }, "carlink-dongle-stop").start()
        activeStop = null
        io.github.gcbond.openhc.common.UsbDongleLease.release(io.github.gcbond.openhc.common.UsbDongleLease.CARLINK)
        statusText = "已停止"
    }

    override fun pauseForActiveSession() {
        pausedForSession = true
        mainHandler.removeCallbacks(watchdog)
        isAdvertising = false
        endpoint?.stopAdvertising()
        onLog("BLE(dongle) 会话进行中：停广播、GATT 服务端保留")
    }

    override fun resumeAfterSession() {
        pausedForSession = false
        onLog("BLE(dongle) 会话结束，恢复广播：active=$active")
        if (active) restartAdvertise(regeneratePin = true)
    }

    override fun restartAdvertise(regeneratePin: Boolean) {
        if (!isAdvertising && SystemClock.elapsedRealtime() - lastAdvertiseStartAt < 2000L) {
            onLog("BLE(dongle) restartAdvertise 跳过：上一次启动还在飞")
            return
        }
        if (regeneratePin) {
            currentPin = generatePin()
            onPinGenerated(currentPin)
        }
        onLog("BLE(dongle) restartAdvertise：regeneratePin=$regeneratePin pin=$currentPin active=$active paused=$pausedForSession")
        serialByte = (serialByte + 1) and 0xFF
        isAdvertising = false
        endpoint?.stopAdvertising()
        mainHandler.postDelayed({
            if (active && !pausedForSession) {
                startAdvertiseInternal()
                scheduleWatchdog()
            }
        }, 250L)
    }

    override fun diagnosticSnapshot(): String = buildString {
        val ep = endpoint
        appendLine("dongle：ready=${ep?.isReady ?: false} status='$statusText'")
        appendLine("dongle 地址=${ep?.bdAddress ?: "无"} active=$active paused=$pausedForSession advertising=$isAdvertising")
        appendLine("serialByte=$serialByte currentPin=$currentPin effectivePin=$effectiveAuthPin reconnectZero=$lastReconnectZeroPin")
        appendLine("lastPhoneManufacturer=$lastPhoneManufacturer lastPhoneModel=$lastPhoneModel")
        appendLine("已连对端=${ep?.connectedPeers() ?: emptyList<String>()}")
    }

    // ── 内部

    /** 找 dongle → 要权限 → 后台起栈 → 回主线程。 */
    private fun ensureEndpoint(onReady: (Boolean) -> Unit) {
        endpoint?.takeIf { it.isReady }?.let {
            onReady(true)
            return
        }
        val dongle: UsbBtDongle? = UsbBtDongles.find(context.applicationContext)
        if (dongle == null) {
            statusText = "USB 上没有找到蓝牙接收器"
            onLog("BLE(dongle) 起不来：USB 上没有蓝牙接收器")
            onReady(false)
            return
        }
        val app = context.applicationContext
        if (!UsbBtPermission.has(app, dongle.device)) {
            statusText = "需要 USB 授权（到首页公共设置里启用外置蓝牙）"
            onLog("BLE(dongle) 起不来：还没有 USB 权限。到首页「公共设置 → 使用外置蓝牙」点一次启用即可")
            onReady(false)
            return
        }
        statusText = "正在初始化，最多十几秒…"
        // 合并包里三入口（HiCar / CarPlay / CarLink）共用一个 dongle：先抢独占租约，
        // 把正在用它的那侧真的停掉，再初始化，否则两边各自 claimInterface 谁都连不上。
        val takenFrom = io.github.gcbond.openhc.common.UsbDongleLease.acquire(io.github.gcbond.openhc.common.UsbDongleLease.CARLINK)
        if (takenFrom != null) {
            onLog("BLE(dongle) dongle 使用权从 $takenFrom 交给 CarLink（已停掉对方协议栈）")
            // 对方刚放手时控制器还在收尾（尤其它正在广播/寻呼）：立刻 open + claim 会拿到一条
            // 命令写得出去、事件一条都读不回来的管子。等半秒再开，实测能显著提高一次成功率。
            runCatching { Thread.sleep(HANDOVER_SETTLE_MS) }
        }
        activeStop = { stop() }
        Thread({
            var ep = UsbBtBleEndpoint(app, { name -> CarlinkGattProfile(name, ::buildServerConnectionPayload, ::handleClientInfo, onLog) }, onLog)
            var result = ep.start(dongle, carNameProvider())
            // 控制器刚从上一方手里换过来时，会有一段「管子是活的但回执一条都不来」的窗口：
            // 实测（2026-12-24）这段时间能到三十秒上下，只重试一次不够。这里按固定间隔反复重建，
            // 每次重建都是全新的 open + claim + 探活，什么时候探活拿到回执什么时候就算接管成功。
            var attempt = 1
            while (result !is UsbBtController.StartResult.Started && attempt < MAX_ATTEMPTS && active) {
                onLog("BLE(dongle) 第 $attempt 次没起来（${describe(result)}），${RETRY_GAP_MS / 1000} 秒后重建再试")
                runCatching { ep.stop() }
                runCatching { Thread.sleep(RETRY_GAP_MS) }
                ep = UsbBtBleEndpoint(app, { name -> CarlinkGattProfile(name, ::buildServerConnectionPayload, ::handleClientInfo, onLog) }, onLog)
                result = ep.start(dongle, carNameProvider())
                attempt++
            }
            val ok = result is UsbBtController.StartResult.Started
            val finalEp = ep
            val finalResult = result
            mainHandler.post {
                if (ok) {
                    endpoint = finalEp
                    statusText = "运行中"
                    onLog("BLE(dongle) 就绪：${dongle.describe()}，地址 ${finalEp.bdAddress}")
                    onReady(true)
                } else {
                    statusText = describe(finalResult)
                    onLog("BLE(dongle) 起不来：$statusText")
                    runCatching { finalEp.stop() }
                    onReady(false)
                }
            }
        }, "carlink-dongle-start").start()
    }

    private fun startAdvertiseInternal() {
        val ep = endpoint
        if (ep == null || !ep.isReady) {
            onLog("BLE(dongle) 广播跳过：栈没就绪")
            return
        }
        val compat15 = protocolCompat10Provider()
        val verMajor: Byte = if (compat15) 0x01 else 0x02
        val verMinor: Byte = if (compat15) 0x05 else 0x00
        val macBytes = dongleMacBytes(ep.bdAddress)
        val servicePayload = byteArrayOf(
            verMajor, verMinor,
            serialByte.toByte(),
            macBytes[0], macBytes[1], macBytes[2], macBytes[3], macBytes[4], macBytes[5],
            0x00, 0x01, 0x00, 0x01,
            0x00, 0x00,
            (-75).toByte(),
        )
        val nameRaw = carNameProvider().toByteArray(Charsets.UTF_8)
        val scanNameBytes = ByteArray(if (compat15) 17 else 16)
        System.arraycopy(nameRaw, 0, scanNameBytes, 0, minOf(nameRaw.size, 16))

        val adv = advertisingData(servicePayload)
        val scanResponse = scanResponseData(scanNameBytes)
        onLog("BLE(dongle) 广播 ver=${if (compat15) "1.5" else "2.0"} carId=${macBytes.joinToString(":") { "%02X".format(it) }}")
        lastAdvertiseStartAt = SystemClock.elapsedRealtime()
        val ok = ep.advertise(adv, scanResponse)
        isAdvertising = ok
        onLog(if (ok) "BLE(dongle) 广播已开（UUID=0000FCFB，pin=$currentPin）" else "BLE(dongle) 广播失败")
    }

    /** ClientInfo 收到：报给上层（触发连接流程），并把 ServerConnectionInfo 推回手机。 */
    private fun handleClientInfo(peer: String, text: String) {
        lastReconnectZeroPin = text.contains("\"pinCodeOrAuthentication\":\"000000\"")
        onPhoneBleConnected(peer)
        if (!active || pausedForSession) return
        scheduleWatchdog()
        val payload = buildServerConnectionPayload()
        val pushed = endpoint?.notify(peer, CarlinkGattProfile.SERVER_CONN_INFO_CHAR_UUID, payload) == true
        if (!pushed) {
            onLog("BLE(dongle) ServerConnectionInfo 没推成功（${payload.size}B，MTU ${endpoint?.mtuOf(peer)}），等手机来读")
        }
    }

    private fun buildServerConnectionPayload(): ByteArray {
        val json = wifiInfoProvider(lastPhoneManufacturer)
        onLog("BLE(dongle) ServerConnectionInfo JSON：$json")
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun scheduleWatchdog() {        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private fun describe(result: UsbBtController.StartResult): String = when (result) {
        is UsbBtController.StartResult.Started -> "运行中"
        UsbBtController.StartResult.NoDongle -> "USB 上没有找到蓝牙接收器"
        UsbBtController.StartResult.NoUsbHost -> "这台车机没有 USB host"
        is UsbBtController.StartResult.NoPermission -> "没有拿到 USB 权限"
        is UsbBtController.StartResult.ClaimFailed -> "打开失败：${result.reason}"
        is UsbBtController.StartResult.InitFailed -> "初始化卡在「${result.step}」，状态码 ${result.status}"
    }

    private fun generatePin(): String = "%06d".format(random.nextInt(1_000_000))

    private fun dongleMacBytes(address: String?): ByteArray {
        val parts = address?.split(":") ?: emptyList()
        if (parts.size == 6) {
            return ByteArray(6) { i -> parts[i].toIntOrNull(16)?.toByte() ?: 0 }
        }
        return byteArrayOf(0x02, 0x00, 0x00, 0x82.toByte(), 0x0A, 0x01)
    }

    companion object {
        private const val WATCHDOG_MS = 60_000L

        /** 从别的入口手里接过 dongle 后，等控制器收尾再 open 的时长。 */
        private const val HANDOVER_SETTLE_MS = 1_500L

        /** 换手后重建再试的间隔：控制器要静一会儿才肯回话，间隔太短纯属白撞。 */
        private const val RETRY_GAP_MS = 6_000L

        /** 最多重建几次。控制器换手后的静默窗口实测可到三十秒，所以给足 8 轮（约 50 秒）。 */
        private const val MAX_ATTEMPTS = 8

        /**
         * 当前活着的 dongle 发现层（没有就是 null）。
         *
         * Application 在进程启动时把它注册进 [io.github.gcbond.openhc.common.UsbDongleLease]：
         * CarPlay/HiCar 要抢 dongle 时，得能真的把 CarLink 这侧停掉，而不是只改个状态。
         */
        @Volatile
        var activeStop: (() -> Unit)? = null

        /** 16 位服务 UUID `0xFCFB`（ICCOA 发现服务）。 */
        private const val ADV_SERVICE_UUID_LE: Int = 0xFCFB

        /** 广播里的车机信息 Service Data 的 16 位 UUID `0x0001`。 */
        private const val ADV_CAR_INFO_1_LE: Int = 0x0001

        /** 扫描响应里车机名 Service Data 的 16 位 UUID `0x0002`。 */
        private const val ADV_CAR_INFO_2_LE: Int = 0x0002

        /**
         * 传统广播数据（≤31 字节）：Flags + 16 位服务 UUID 列表 + 车机信息 Service Data。
         * 与系统蓝牙 `AdvertiseData.Builder` 拼出来的空口字节逐个对齐。
         */
        fun advertisingData(servicePayload: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            out.write(byteArrayOf(0x02, 0x01, 0x06), 0, 3)
            out.write(byteArrayOf(0x03, 0x03, (ADV_SERVICE_UUID_LE and 0xFF).toByte(), ((ADV_SERVICE_UUID_LE ushr 8) and 0xFF).toByte()), 0, 4)
            writeServiceData(out, ADV_CAR_INFO_1_LE, servicePayload)
            return out.toByteArray()
        }

        /** 扫描响应数据：车机名的 Service Data（16 或 17 字节）。 */
        fun scanResponseData(nameBytes: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            writeServiceData(out, ADV_CAR_INFO_2_LE, nameBytes)
            return out.toByteArray()
        }

        private fun writeServiceData(out: java.io.ByteArrayOutputStream, uuid16: Int, payload: ByteArray) {
            val length = 1 + 2 + payload.size
            out.write(length)
            out.write(0x16) // AD 类型：16 位 UUID 的 Service Data
            out.write(uuid16 and 0xFF)
            out.write((uuid16 ushr 8) and 0xFF)
            out.write(payload, 0, payload.size)
        }
    }
}
