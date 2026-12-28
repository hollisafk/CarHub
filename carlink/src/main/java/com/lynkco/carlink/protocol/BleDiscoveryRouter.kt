package com.lynkco.carlink.protocol

/**
 * 两条 BLE 发现通道之间的路由：默认走车机自带蓝牙，公共设置里开了「使用外置蓝牙」时走外置 dongle。
 *
 * 为什么要有它：广播/GATT 的调用点散在 [com.lynkco.carlink.carlink.CarLinkManager] 里十几处，
 * 上层只该看到一个「发现层」，选哪颗蓝牙是这一层的事；切通道时也只在这里换实例，调用方无感。
 *
 * 选路在一次 [start] 里定下来，直到 [stop] 为止不变——中途换底层会让已经握手的手机失联。
 */
class BleDiscoveryRouter(
    private val useDongle: () -> Boolean,
    private val system: () -> BleDiscovery,
    private val dongle: () -> BleDiscovery,
    private val classic: () -> BleDiscovery = { system() },
) : BleDiscovery {

    private val systemImpl: BleDiscovery by lazy(system)
    private val dongleImpl: BleDiscovery by lazy(dongle)

    /** 系统蓝牙的经典蓝牙（RFCOMM）实现：Android 4.1–4.4 没有 BLE 广播，只能走它。 */
    private val classicImpl: BleDiscovery by lazy(classic)

    @Volatile
    private var current: BleDiscovery? = null

    @Volatile
    private var usingDongle = false

    /** 最近一次「外置蓝牙起不来、退回系统蓝牙」的原因（诊断用，没退回就是空串）。 */
    @Volatile
    var lastFallbackReason: String = ""
        private set

    /** 现在走的是不是外置蓝牙（诊断/界面显示用）。 */
    val onDongle: Boolean
        get() = usingDongle

    /** 路由层自己会兜底退回系统蓝牙，不需要再往上抛。 */
    override var onUnavailable: ((String) -> Unit)? = null

    private fun impl(): BleDiscovery = current ?: systemImpl

    override val currentPin: String get() = impl().currentPin

    override val lastReconnectZeroPin: Boolean get() = impl().lastReconnectZeroPin

    override val lastPhoneManufacturer: String get() = impl().lastPhoneManufacturer

    override val lastPhoneModel: String get() = impl().lastPhoneModel

    override val effectiveAuthPin: String get() = impl().effectiveAuthPin

    override val advertisingRunning: Boolean get() = impl().advertisingRunning

    override fun start() {
        val wantDongle = runCatching { useDongle() }.getOrDefault(false)
        // 系统蓝牙的「BLE 广播」是 API 21 才有的；Android 4.1–4.4 上系统蓝牙只有经典蓝牙
        // （RFCOMM，API 5+），所以这些版本走 ClassicBtDiscovery —— 和 HiCar 在老车机上
        // 用 BluetoothServerSocket 等手机连上来是同一套做法。
        val systemBleSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP
        if (wantDongle) {
            // 外置通道起不来（没插 dongle、没权限、claim 失败）就自动退回系统蓝牙那一条：
            // 5.0+ 退回 BLE，4.x 退回经典蓝牙 RFCOMM。
            dongleImpl.onUnavailable = { reason -> fallbackToSystem(reason) }
            usingDongle = true
            current = dongleImpl
            dongleImpl.start()
            return
        }
        usingDongle = false
        current = if (systemBleSupported) systemImpl else classicImpl
        current?.start()
    }

    /** 外置通道不可用：清干净再起系统蓝牙，对外行为与「没开外置蓝牙」一致。 */
    private fun fallbackToSystem(reason: String) {
        if (current !== dongleImpl) return
        runCatching { dongleImpl.stop() }
        dongleImpl.onUnavailable = null
        usingDongle = false
        lastFallbackReason = reason
        val target = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            systemImpl
        } else {
            classicImpl
        }
        current = target
        target.start()
    }

    override fun stop() {
        current?.stop()
        current = null
        usingDongle = false
    }

    override fun pauseForActiveSession() {
        current?.pauseForActiveSession()
    }

    override fun resumeAfterSession() {
        current?.resumeAfterSession()
    }

    override fun restartAdvertise(regeneratePin: Boolean) {
        current?.restartAdvertise(regeneratePin)
    }

    override fun diagnosticSnapshot(): String = buildString {
        appendLine("发现通道：${if (usingDongle) "外置 dongle" else "车机自带蓝牙"}")
        if (lastFallbackReason.isNotEmpty()) appendLine("外置蓝牙退回过：$lastFallbackReason")
        appendLine(current?.diagnosticSnapshot() ?: "发现层还没启动")
    }
}
