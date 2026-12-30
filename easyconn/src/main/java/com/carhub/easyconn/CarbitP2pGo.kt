package com.carhub.easyconn

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface

/** Wi-Fi Direct 组信息（车机当 GO 时给二维码用） */
data class P2pGroupInfo(
    /** 车机 P2P 设备名，手机端拿二维码里的 `name` 精确匹配这个值 */
    val deviceName: String,
    /** 组网 SSID（DIRECT-xx-xxxx） */
    val ssid: String,
    val passphrase: String,
    /** GO 侧地址，手机入组后用它连会话端口 */
    val goIp: String,
    /** 实际建组频率（MHz）；Android 10 以下读不到时为 0 */
    val freqMhz: Int = 0,
)

/**
 * 亿连车机侧 Wi-Fi Direct GO（独立实现，不依赖 CarLink）。
 *
 * 建组细节沿用之前在真机上验证通过的参数：
 *  - 固定 2.4GHz ch6（2437），手机端 P2P 扫描只扫 1/6/11 社交信道；
 *  - Android 10+ 用持久组（enablePersistentMode），避免空组约 10s 被框架 reason=IDLE 拆掉；
 *  - 组名 `DIRECT-Ck-<机型>`、密码 `carhub<hex>`；
 *  - 读回本机真实 `WifiP2pDevice.deviceName` 填进二维码 `name`（手机端严格相等匹配）。
 */
class CarbitP2pGo(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    companion object {
        const val DEVICE_PREFIX = "CarLink-"
        const val DEFAULT_GO_IP = "192.168.49.1"
        private const val PREFS = "easyconn_p2p"
        private const val KEY_LAST_PEER_MAC = "last_peer_mac"
        private const val KEY_RECENT_INVITE_FAILED_MAC = "recent_invite_failed_mac"
    }

    private fun p2pPrefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    var ssid: String = ""
        private set

    @Volatile
    var passphrase: String = ""
        private set

    @Volatile
    var channel: Int = 6
        private set

    @Volatile
    var connectType: Int = 1
        private set

    @Volatile
    var transportReady: Boolean = false
        private set

    @Volatile
    var p2pDeviceName: String = ""

    @Volatile
    var p2pSelfName: String? = null

    @Volatile
    var p2pGoMode: Boolean = false

    /** 每次 releaseGroup 递增，用于取消仍在等待/重试的旧 start() 调用 */
    @Volatile
    private var runGen = 0

    /** 用户选择的频段："24"=2.4GHz（默认，CarWith 兼容）、"5"=5GHz */
    @Volatile
    var requestedBand: String = "24"
        private set

    /** 目标频率：2.4GHz 固定 ch6/2437；5GHz 固定 ch149/5745（避开部分驱动拒绝的 ch36） */
    @Volatile
    var targetFreqMhz: Int = 2437
        private set

    /** 当前组实际频率（API29+ 读 group.frequency；旧系统为 0） */
    @Volatile
    var activeFreqMhz: Int = 0
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var lastP2pAttemptAt = 0L

    fun setBand(band: String) {
        val b = if (band == "5") "5" else "24"
        requestedBand = b
        targetFreqMhz = if (b == "5") 5745 else 2437
        onLog("[Carbit/P2P] 选择 Wi-Fi 直连频段：${if (b == "5") "5GHz ch149(5745)" else "2.4GHz ch6(2437)"}")
    }

    fun bandLabel(freqMhz: Int = activeFreqMhz): String =
        if (freqMhz >= 5000) "5GHz" else if (freqMhz > 0) "2.4GHz" else if (requestedBand == "5") "5GHz" else "2.4GHz"

    fun targetBandLabel(): String = if (requestedBand == "5") "5GHz" else "2.4GHz"

    private fun freqMatchesTarget(freqMhz: Int): Boolean =
        if (targetFreqMhz >= 5000) freqMhz >= 5000 else freqMhz in 2400..2500

    /** 稳定的 P2P 设备名：CarLink-<机型>（长度控制在 32 字节内，去掉非 ASCII 安全字符） */
    fun deviceName(): String {
        val model = runCatching { android.os.Build.MODEL ?: "" }.getOrDefault("")
        val tail = model.ifBlank { "HeadUnit" }
            .replace(Regex("[^A-Za-z0-9_-]"), "")
            .take(18)
            .ifBlank { "HeadUnit" }
        return DEVICE_PREFIX + tail
    }

    /**
     * 建组当 GO 并返回组信息；失败返回 null。会阻塞，别在主线程调。
     */
    fun start(timeoutMs: Long = 20000): P2pGroupInfo? {
        val name = deviceName()
        onLog("[Carbit/P2P] 建组准备：deviceName=$name")
        val myRun = runGen
        val ok = ensureP2pGo(name, timeoutMs, myRun)
        if (myRun != runGen) {
            onLog("[Carbit/P2P] 建组过程已被取消（切热点/切频段），清理可能残留的 GO 组")
            removeGroupQuiet("stale-start")
            markP2pGroupLost("stale-start")
            return null
        }
        if (!ok) {
            onLog("[Carbit/P2P] ${timeoutMs}ms 内没建起 GO 组（connectType=$connectType ssid=$ssid）")
            return null
        }
        // 出名靠的是 peer 的 WifiP2pDevice.deviceName，setDeviceName 是 @hide 不一定生效，
        // 所以等一会儿用 requestDeviceInfo 读回真值填进码里。
        var selfName = p2pSelfName
        var waited = 0L
        while (selfName.isNullOrBlank() && waited < 3000) {
            requestP2pSelfName()
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
            }
            waited += 400
            selfName = p2pSelfName
        }
        val qrName = selfName?.takeIf { it.isNotBlank() } ?: name
        if (myRun != runGen) {
            onLog("[Carbit/P2P] 读设备名期间已取消建组 -> 清理 GO 组")
            removeGroupQuiet("stale-after-name")
            markP2pGroupLost("stale-after-name")
            return null
        }
        if (qrName != name) {
            onLog("[Carbit/P2P] setDeviceName 未生效，改用读回的真实设备名：$qrName（期望 $name）")
        }
        val ip = getP2pIpv4() ?: DEFAULT_GO_IP
        val info = P2pGroupInfo(
            deviceName = qrName,
            ssid = ssid,
            passphrase = passphrase,
            goIp = ip,
            freqMhz = activeFreqMhz,
        )
        onLog("[Carbit/P2P] GO 就绪 ssid=${info.ssid} ip=${info.goIp} name=${info.deviceName} band=${bandLabel(info.freqMhz)} freq=${info.freqMhz}")
        startKeepAlive(info)
        // 手机 CarWith 扫码后自己会走 P2pController.connect(码里的 name) → discoverPeers → 匹配 deviceName → WifiP2pManager.connect，
        // 不需要 GO 侧主动邀约；实测 GO 主动 invite 只会让手机 peer 变 INVITED 并触发 WifiP2pService 「Unhandled message」。
        // 要回退旧行为可在 carbit.cfg 写 invite=1。
        if (cfg("invite", "0") == "1") {
            startInviteLoop(info)
        } else {
            onLog("[Carbit/P2P] 不主动邀约（invite=0，等手机按二维码 name 自己 connect）")
        }
        return info
    }

    private fun cfg(key: String, def: String): String =
        runCatching {
            CarbitSessionServer.readCfg(context)[key]?.firstOrNull()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: def

    @Volatile
    private var inviteRunning = false
    @Volatile
    private var inviteThread: Thread? = null
    @Volatile
    private var inviteGen = 0

    /**
     * 车机当 GO 的同时主动邀约：手机扫完码只会「扫描 peer 等匹配」，
     * 它自己的 `qrDeviceName` 常常是空的，所以由 GO 侧发 invitation 把手机拉进组。
     */
    private fun startInviteLoop(info: P2pGroupInfo) {
        if (inviteRunning) return
        inviteRunning = true
        val gen = ++inviteGen
        val t = Thread({
            var n = 0
            while (inviteRunning && gen == inviteGen) {
                n++
                val sent = runCatching { invitePeerToGroup() }.getOrDefault(false)
                if (sent) onLog("[Carbit/P2P] 第 $n 轮已向手机发出入组邀约")
                // 组里已有客户端就停：requestGroupInfo.clientList 非空
                if (runCatching { p2pClientCount() }.getOrDefault(0) > 0) {
                    onLog("[Carbit/P2P] 手机已入组（客户端数>0），停止邀约")
                    break
                }
                try {
                    Thread.sleep(if (sent) 2000 else 3500)
                } catch (_: InterruptedException) {
                    break
                }
            }
            onLog("[Carbit/P2P] 邀约线程退出（${info.deviceName}）")
        }, "CarbitP2pInvite")
        t.isDaemon = true
        inviteThread = t
        t.start()
    }

    @Volatile
    private var keepAliveThread: Thread? = null

    @Volatile
    private var keepAliveRunning = false
    @Volatile
    private var keepAliveGen = 0

    /**
     * Android 会在「GO 组里没有客户端」约 10 秒后自己拆组（实测 20:26:49 建好、20:26:59 掉），
     * 而手机扫码->扫描->匹配->连接要更久，所以必须保活：组掉了就按同一个设备名重建。
     */
    private fun startKeepAlive(info: P2pGroupInfo) {
        if (keepAliveRunning) return
        keepAliveRunning = true
        val gen = ++keepAliveGen
        val t = Thread({
            var missCount = 0
            var rebuilds = 0
            while (keepAliveRunning && gen == keepAliveGen) {
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
                if (!keepAliveRunning) break
                val alive = isP2pGoActive()
                if (alive) {
                    if (missCount > 0) onLog("[Carbit/P2P] 保活：组仍在（之前误判 $missCount 次）")
                    missCount = 0
                    continue
                }
                missCount++
                if (missCount < 2) continue
                missCount = 0
                rebuilds++
                onLog("[Carbit/P2P] 保活：GO 组不在了 -> 第 $rebuilds 次重建（deviceName=${info.deviceName}）")
                markP2pGroupLost("keepalive")
                val ok = ensureP2pGo(info.deviceName, 15000)
                if (!keepAliveRunning || gen != keepAliveGen) {
                    onLog("[Carbit/P2P] 保活重建完成但已被取消 -> 清理 GO 组")
                    removeGroupQuiet("keepalive-stale")
                    markP2pGroupLost("keepalive-stale")
                    break
                }
                if (ok && ssid.isNotBlank()) {
                    onLog("[Carbit/P2P] 保活：重建成功 ssid=$ssid ip=${getP2pIpv4() ?: DEFAULT_GO_IP}")
                } else {
                    onLog("[Carbit/P2P] 保活：重建失败，继续下一轮（connectType=$connectType）")
                }
            }
            onLog("[Carbit/P2P] 保活线程退出")
        }, "CarbitP2pKeepAlive")
        t.isDaemon = true
        keepAliveThread = t
        t.start()
    }

    @SuppressLint("MissingPermission")
    private fun startWifiP2pGroup(retryCount: Int = 0) {
        // 上层会短时间内连打几次建组请求，重复的 createGroup 只会刷屏并撞 BUSY，这里把 1.5 秒内的重复首轮调用吞掉。
        val now = android.os.SystemClock.elapsedRealtime()
        if (retryCount == 0 && now - lastP2pAttemptAt < 1500L) {
            onLog("[Carbit/P2P] createGroup already in flight -> skip duplicate request")
            return
        }
        lastP2pAttemptAt = now
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null && !wifiManager.isWifiEnabled) {
                try {
                    @Suppress("DEPRECATION")
                    wifiManager.isWifiEnabled = true
                    onLog("[Carbit/P2P] Wi-Fi was disabled; requested enable before P2P group creation")
                } catch (t: Throwable) {
                    onLog("[Carbit/P2P] enable Wi-Fi before P2P failed: ${t.message}")
                }
            }
            val mgr = p2pManager ?: (context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager)
            if (mgr == null) {
                onLog("[Carbit/P2P] WifiP2pManager unavailable")
                return
            }
            p2pManager = mgr
            val ch = p2pChannel ?: mgr.initialize(context.applicationContext, Looper.getMainLooper(), null).also { p2pChannel = it }
            // 系统「连接邀请」确认框改由 P2pInvitationAcceptService（无障碍）自动点击“接受”。
            if (p2pDeviceName.isNotBlank()) {
                // setDeviceName 是 @hide（公开 SDK 里没有），只能反射；失败也别停，稍后读回真实设备名
                runCatching {
                    val m = WifiP2pManager::class.java.getMethod(
                        "setDeviceName",
                        WifiP2pManager.Channel::class.java,
                        String::class.java,
                        WifiP2pManager.ActionListener::class.java,
                    )
                    m.invoke(mgr, ch, p2pDeviceName, null)
                }.onFailure { onLog("[Carbit/P2P] WARN setDeviceName(@hide) failed: ${it.javaClass.simpleName}") }
                onLog("[Carbit/P2P] Wi-Fi P2P device name -> $p2pDeviceName")
            }
            // 安卓 13 起 P2P 归「附近的 WiFi 设备」，没授权时 createGroup 只会回 reason=0，很难看出原因。
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                onLog("[Carbit/P2P] WARN NEARBY_WIFI_DEVICES not granted -> Wi-Fi P2P createGroup will fail (reason=0)")
            }
            onLog("[Carbit/P2P] Wi-Fi P2P requestGroupInfo (retry=$retryCount)")
            mgr.requestGroupInfo(ch) { existing ->
                if (existing != null && existing.isGroupOwner && !existing.networkName.isNullOrEmpty()) {
                    val existingFreq = if (Build.VERSION.SDK_INT >= 29) existing.frequency else 0
                    onLog("[Carbit/P2P] Wi-Fi P2P existing group found: ssid=${existing.networkName} owner=true freq=$existingFreq target=$targetFreqMhz")
                    if (existingFreq > 0 && !freqMatchesTarget(existingFreq) && retryCount < 4) {
                        onLog("[Carbit/P2P] 现有组频段 ${existingFreq}MHz 与目标 ${targetFreqMhz}MHz 不符 -> removeGroup 后重建")
                        markP2pGroupLost("band-mismatch")
                        val restart = Runnable {
                            lastP2pAttemptAt = 0L
                            startWifiP2pGroup(retryCount + 1)
                        }
                        mainHandler.postDelayed({
                            runCatching {
                                mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                                    override fun onSuccess() { mainHandler.postDelayed(restart, 700L) }
                                    override fun onFailure(reason: Int) { mainHandler.postDelayed(restart, 700L) }
                                })
                            }.onFailure { restart.run() }
                        }, 200L)
                        return@requestGroupInfo
                    }
                    applyP2pGroup(existing)
                } else {
                    onLog("[Carbit/P2P] Wi-Fi P2P no existing owned group (existing=${existing != null}) -> createGroup")
                    val listener = object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            onLog("[Carbit/P2P] Wi-Fi P2P createGroup() success, querying group info…")
                            pollGroupInfo(mgr, ch, attempt = 0)
                        }

                        override fun onFailure(reason: Int) {
                            onLog("[Carbit/P2P] Wi-Fi P2P createGroup() failed reason=$reason (retry=$retryCount)")
                            mgr.requestGroupInfo(ch) { grp ->
                                onLog("[Carbit/P2P] Wi-Fi P2P onFailure group check: grp=${grp != null} owner=${grp?.isGroupOwner} ssid=${grp?.networkName}")
                                if (grp != null && grp.isGroupOwner && !grp.networkName.isNullOrEmpty()) {
                                    applyP2pGroup(grp)
                                } else if (retryCount < 4) {
                                    if (reason == WifiP2pManager.BUSY) {
                                        try {
                                            mgr.removeGroup(ch, null)
                                        } catch (_: Throwable) {}
                                    }
                                    mainHandler.postDelayed({ startWifiP2pGroup(retryCount + 1) }, 1200L)
                                }
                            }
                        }
                    }
                    // 两个关键点（实测驱动默认行为都不对）：
                    // 1) 默认建组落在 5GHz(CH157/5785)。手机端做 P2P 扫描只扫 1/6/11 社交信道，
                    //    根本扫不到 5G 的 GO，亿连手机助手就会报「请确保车机支持 WLAN 直连功能」。
                    //    -> 默认固定 2.4GHz ch6(2437)，UI 可切换 5GHz（ch149/5745）。
                    // 2) 框架对「没有任何客户端的自主组」约 10s 后 reason=IDLE 自行拆组。
                    //    持久组不会被这块拆掉。
                    val cfg = if (Build.VERSION.SDK_INT >= 29) runCatching {
                        // build() 校验：持久组必须同时给 networkName + passphrase，否则 IllegalStateException。
                        // SSID 必须以 DIRECT- 开头且 <=32 字节；PSK 8~63 位 ASCII。
                        val suffix = (android.os.Build.MODEL ?: "Car")
                            .replace(Regex("[^A-Za-z0-9_-]"), "")
                            .take(18).ifBlank { "Car" }
                        WifiP2pConfig.Builder()
                            .setNetworkName("DIRECT-Ck-$suffix")
                            .setPassphrase("carhub" + Integer.toHexString((android.os.Build.MODEL ?: "c").hashCode()))
                            .setGroupOperatingFrequency(targetFreqMhz)  // band 与 freq 互斥，只能给一个
                            .enablePersistentMode(true)
                            .build()
                    }.onFailure { onLog("[Carbit/P2P] WARN build WifiP2pConfig failed: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull() else null
                    if (cfg != null) {
                        onLog("[Carbit/P2P] Wi-Fi P2P createGroup(config): band=${targetBandLabel()} freq=$targetFreqMhz persistent=true")
                        try {
                            mgr.createGroup(ch, cfg, listener)
                        } catch (t: Throwable) {
                            onLog("[Carbit/P2P] createGroup(config) threw ${t.javaClass.simpleName} -> fallback plain createGroup")
                            mgr.createGroup(ch, listener)
                        }
                    } else {
                        if (Build.VERSION.SDK_INT < 29 && requestedBand == "5") {
                            onLog("[Carbit/P2P] 系统低于 Android 10，无法指定 5GHz，使用系统默认建组")
                        }
                        mgr.createGroup(ch, listener)
                    }
                }
            }
        } catch (t: Throwable) {
            onLog("[Carbit/P2P] Wi-Fi P2P init error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollGroupInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
        mgr.requestGroupInfo(ch) { grp ->
            if (grp != null && !grp.networkName.isNullOrEmpty()) {
                onLog("[Carbit/P2P] Wi-Fi P2P group info ready on attempt=$attempt ssid=${grp.networkName} owner=${grp.isGroupOwner}")
                applyP2pGroup(grp)
            } else if (attempt < 4) {
                onLog("[Carbit/P2P] Wi-Fi P2P group info null on attempt=$attempt -> retry")
                mainHandler.postDelayed({ pollGroupInfo(mgr, ch, attempt + 1) }, 500L)
            } else {
                onLog("[Carbit/P2P] Wi-Fi P2P group info timeout after ${attempt + 1} attempts")
            }
        }
    }

    private fun applyP2pGroup(group: WifiP2pGroup) {
        ssid = group.networkName.orEmpty().ifEmpty { ssid }
        passphrase = group.passphrase.orEmpty().ifEmpty { passphrase }
        val freq = if (Build.VERSION.SDK_INT >= 29) group.frequency else 0
        activeFreqMhz = freq
        channel = when {
            freq >= 5000 -> (freq - 5000) / 5
            freq in 2412..2484 -> (freq - 2407) / 5
            else -> if (targetFreqMhz >= 5000) 149 else 6
        }
        connectType = 1
        transportReady = true
        val actualFreq = if (freq > 0) freq else channelToFreq(channel)
        onLog("[Carbit/P2P] Wi-Fi P2P GO ready: SSID=$ssid psk=${passphrase.take(2)}*** freq=$actualFreq band=${bandLabel(freq)} target=${targetBandLabel()} type=1(P2P)")
        if (freq > 0 && !freqMatchesTarget(freq)) {
            onLog("[Carbit/P2P] WARN 实际频段 ${freq}MHz 与目标 ${targetFreqMhz}MHz 不一致（系统可能忽略了指定频段）")
        }
        requestP2pSelfName()
    }

    /**
     * 读本机 P2P 设备名。亿连手机端是用二维码里的 `name` 与扫描到的
     * `WifiP2pDevice.deviceName` 做精确匹配，所以出码前必须拿到这个真值。
     */
    fun requestP2pSelfName() {
        val mgr = p2pManager ?: return
        val ch = p2pChannel ?: return
        runCatching {
            @SuppressLint("MissingPermission")
            mgr.requestDeviceInfo(ch) { dev ->
                val n = dev?.deviceName?.trim()
                if (!n.isNullOrEmpty()) {
                    p2pSelfName = n
                    onLog("[Carbit/P2P] Wi-Fi P2P self device name = $n")
                } else {
                    onLog("[Carbit/P2P] WARN P2P requestDeviceInfo returned empty deviceName")
                }
            }
        }.onFailure { onLog("[Carbit/P2P] WARN requestDeviceInfo failed: ${it.javaClass.simpleName}") }
    }

    /** 确保本机已是 Wi-Fi Direct GO。会阻塞等待，别在主线程调。 */
    fun ensureP2pGo(deviceName: String, timeoutMs: Long = 20000, expectedRunGen: Int = -1): Boolean {
        p2pDeviceName = deviceName
        p2pGoMode = true
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        if (transportReady && connectType != 1) {
            onLog("[Carbit/P2P] 旧传输状态残留 -> 清状态再建 P2P 组")
            markP2pGroupLost("reset")
        }
        if (transportReady && connectType == 1 && activeFreqMhz > 0 && !freqMatchesTarget(activeFreqMhz)) {
            onLog("[Carbit/P2P] 当前 GO 频段 ${activeFreqMhz}MHz 与目标 ${targetFreqMhz}MHz 不符 -> 先拆旧组")
            removeGroupQuiet("band-change")
            markP2pGroupLost("band-change")
        }
        lastP2pAttemptAt = 0L
        var attempt = 0
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (expectedRunGen >= 0 && expectedRunGen != runGen) return false
            if (connectType == 1 && transportReady && ssid.isNotBlank()) return true
            if (attempt % 5 == 0) startWifiP2pGroup()
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
            }
            attempt++
        }
        if (expectedRunGen >= 0 && expectedRunGen != runGen) return false
        return connectType == 1 && transportReady && ssid.isNotBlank()
    }

    /** 同步问一次「组还在、且本机仍是 GO」。 */
    @SuppressLint("MissingPermission")
    fun isP2pGoActive(timeoutMs: Long = 2500): Boolean {
        val mgr = p2pManager ?: (context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager) ?: return false
        p2pManager = mgr
        val ch = p2pChannel ?: runCatching {
            mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
        }.getOrNull()?.also { p2pChannel = it } ?: return false
        val latch = java.util.concurrent.CountDownLatch(1)
        val owner = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching {
            mgr.requestGroupInfo(ch) { grp ->
                owner.set(grp != null && grp.isGroupOwner && !grp.networkName.isNullOrEmpty())
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return owner.get()
    }

    /** 组被框架拆掉后把 P2P 相关状态清干净，否则 ensureP2pGo 会拿旧字段误判「已就绪」 */
    fun markP2pGroupLost(reason: String) {
        if (connectType == 1 || transportReady) onLog("[Carbit/P2P] Wi-Fi P2P 组已丢失（$reason）-> 清状态准备重建")
        connectType = 0
        transportReady = false
        ssid = ""
        passphrase = ""
        activeFreqMhz = 0
        lastP2pAttemptAt = 0L
    }

    @SuppressLint("MissingPermission")
    private fun removeGroupQuiet(reason: String) {
        val mgr = p2pManager ?: runCatching {
            context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }.getOrNull()?.also { p2pManager = it }
        val ch = p2pChannel ?: mgr?.let { runCatching {
            it.initialize(context.applicationContext, Looper.getMainLooper(), null)
        }.getOrNull() }?.also { p2pChannel = it }
        if (mgr == null || ch == null) return
        runCatching {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { onLog("[Carbit/P2P] removeGroup 成功（$reason）") }
                override fun onFailure(reasonCode: Int) { onLog("[Carbit/P2P] removeGroup 失败 reason=$reasonCode（$reason）") }
            })
        }.onFailure { onLog("[Carbit/P2P] removeGroup 异常（$reason）${it.javaClass.simpleName}") }
    }

    /** 停掉当前 GO 组并清状态（切热点/切频段/退出界面时调用） */
    fun releaseGroup(reason: String = "release") {
        runGen++
        keepAliveRunning = false
        keepAliveGen++
        keepAliveThread = null
        inviteRunning = false
        inviteGen++
        inviteThread = null
        removeGroupQuiet(reason)
        markP2pGroupLost(reason)
    }

    /** GO 主动邀约对端入组（默认不走，cfg invite=1 才启用）。 */
    @SuppressLint("MissingPermission")
    fun invitePeerToGroup(waitPeersMs: Long = 4000): Boolean {
        val mgr = p2pManager ?: runCatching {
            context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }.getOrNull()?.also { p2pManager = it } ?: return false
        val ch = p2pChannel ?: runCatching {
            mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
        }.getOrNull()?.also { p2pChannel = it } ?: return false

        val latch = java.util.concurrent.CountDownLatch(1)
        val peers = ArrayList<android.net.wifi.p2p.WifiP2pDevice>()
        runCatching {
            mgr.requestPeers(ch) { list ->
                list?.deviceList?.forEach { d ->
                    if (!d.deviceAddress.isNullOrBlank()) peers.add(d)
                }
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(waitPeersMs, java.util.concurrent.TimeUnit.MILLISECONDS) }

        if (peers.isEmpty()) {
            onLog("[Carbit/P2P] Wi-Fi P2P 邀约：peers 为空，重新 discover")
            runCatching { mgr.discoverPeers(ch, null) }
            return false
        }
        onLog("[Carbit/P2P] Wi-Fi P2P 邀约候选 peers=${peers.joinToString { "${it.deviceName}/${it.deviceAddress}" }}")

        for (dev in peers) {
            val okFlag = java.util.concurrent.atomic.AtomicBoolean(false)
            val okLatch = java.util.concurrent.CountDownLatch(1)
            val cfg = WifiP2pConfig().apply {
                deviceAddress = dev.deviceAddress
                @Suppress("DEPRECATION")
                groupOwnerIntent = 15
            }
            runCatching {
                mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        okFlag.set(true)
                        okLatch.countDown()
                        onLog("[Carbit/P2P] Wi-Fi P2P 邀约已发出 -> ${dev.deviceAddress} (${dev.deviceName})")
                    }

                    override fun onFailure(reason: Int) {
                        okLatch.countDown()
                        onLog("[Carbit/P2P] Wi-Fi P2P 邀约失败 ${dev.deviceAddress} (${dev.deviceName}) reason=$reason")
                    }
                })
            }.onFailure { okLatch.countDown() }
            runCatching { okLatch.await(3000, java.util.concurrent.TimeUnit.MILLISECONDS) }
            if (okFlag.get()) return true
        }
        return false
    }

    /** 当前 GO 组里的客户端数（0 表示手机还没入组） */
    @SuppressLint("MissingPermission")
    fun p2pClientCount(timeoutMs: Long = 2500): Int {
        val mgr = p2pManager ?: return 0
        val ch = p2pChannel ?: return 0
        val latch = java.util.concurrent.CountDownLatch(1)
        val cnt = java.util.concurrent.atomic.AtomicInteger(0)
        runCatching {
            mgr.requestGroupInfo(ch) { grp ->
                val n = grp?.clientList?.size ?: 0
                if (n > 0) {
                    cnt.set(n)
                    grp?.clientList?.forEach { c ->
                        onLog("[Carbit/P2P] Wi-Fi P2P 客户端已入组：${c.deviceAddress} (${c.deviceName})")
                    }
                }
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return cnt.get()
    }

    /** 已建立投屏会话时调用：把当前组内客户端的 P2P MAC 记为“最近连接过的设备”，并清除上次邀约失败标记 */
    fun rememberCurrentClientAsync() {
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr == null || ch == null) {
            onLog("[Carbit/P2P] WARN 记录最近连接设备失败：p2pManager=${p2pManager != null} channel=${p2pChannel != null}")
            return
        }
        onLog("[Carbit/P2P] 记录最近连接设备：查询 GO 组客户端…")
        var saved = false
        var fallbackStarted = false
        fun runFallback(reason: String) {
            if (saved || fallbackStarted) return
            fallbackStarted = true
            onLog("[Carbit/P2P] 记录最近连接设备：$reason，改用 requestPeers/系统白名单兜底")
            runCatching {
                mgr.requestPeers(ch) { p ->
                    val list = p?.deviceList?.toList().orEmpty()
                    onLog("[Carbit/P2P] requestPeers 返回 peers=${list.joinToString { "${it.deviceAddress}/${it.deviceName}/status=${it.status}" }}")
                    val accept = runCatching {
                        android.provider.Settings.System.getString(context.contentResolver, "wifi_p2p_accept_mac")
                    }.getOrNull()?.trim().orEmpty()
                    val dev = list.firstOrNull { it.deviceAddress.equals(accept, true) }
                        ?: list.firstOrNull { it.status == android.net.wifi.p2p.WifiP2pDevice.CONNECTED }
                    val addr = dev?.deviceAddress?.trim().orEmpty().ifBlank { accept }
                    if (addr.isNotBlank() && addr.contains(":")) {
                        saveRecentPeer(addr, dev?.deviceName ?: "recent-phone")
                        saved = true
                    } else {
                        onLog("[Carbit/P2P] 记录最近连接设备失败：peers 中无已连接设备，MIUI 白名单也为空")
                    }
                }
            }.onFailure { onLog("[Carbit/P2P] requestPeers 兜底异常 ${it.javaClass.simpleName}: ${it.message}") }
            mainHandler.postDelayed({
                if (saved) return@postDelayed
                val accept = runCatching {
                    android.provider.Settings.System.getString(context.contentResolver, "wifi_p2p_accept_mac")
                }.getOrNull()?.trim().orEmpty()
                onLog("[Carbit/P2P] 最近连接设备兜底：MIUI wifi_p2p_accept_mac='$accept'")
                if (accept.isNotBlank() && accept.contains(":")) {
                    saveRecentPeer(accept, "miui-accept-mac")
                    saved = true
                }
            }, 1200L)
        }
        runCatching {
            mgr.requestGroupInfo(ch) { grp ->
                val clients = grp?.clientList?.toList().orEmpty()
                onLog("[Carbit/P2P] requestGroupInfo grp=${grp?.networkName} owner=${grp?.isGroupOwner} clients=${clients.joinToString { "${it.deviceAddress}/${it.deviceName}" }}")
                val c = clients.firstOrNull()
                val addr = c?.deviceAddress?.trim().orEmpty()
                if (addr.isNotBlank()) {
                    saveRecentPeer(addr, c?.deviceName.orEmpty())
                    saved = true
                } else {
                    runFallback("clientList 为空")
                }
            }
        }.onFailure { onLog("[Carbit/P2P] requestGroupInfo 异常 ${it.javaClass.simpleName}: ${it.message}"); runFallback("调用异常") }
        mainHandler.postDelayed({ if (!saved) runFallback("callback 超时未返回") }, 1500L)
    }

    private fun saveRecentPeer(addr: String, name: String) {
        p2pPrefs().edit()
            .putString(KEY_LAST_PEER_MAC, addr)
            .remove(KEY_RECENT_INVITE_FAILED_MAC)
            .apply()
        onLog("[Carbit/P2P] 已记住最近连接设备：$addr ($name)")
    }

    private fun requestPeersList(waitMs: Long): ArrayList<android.net.wifi.p2p.WifiP2pDevice> {
        val mgr = p2pManager ?: return ArrayList()
        val ch = p2pChannel ?: return ArrayList()
        val latch = java.util.concurrent.CountDownLatch(1)
        val list = ArrayList<android.net.wifi.p2p.WifiP2pDevice>()
        runCatching {
            mgr.requestPeers(ch) { p ->
                p?.deviceList?.forEach { d ->
                    if (!d.deviceAddress.isNullOrBlank()) list.add(d)
                }
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return list
    }

    /**
     * 针对“最近连接过的设备”尝试一次主动邀约：
     *  - 只对 last_peer_mac 发起，不向其他陌生 peer 发；
     *  - 一旦开始尝试就记录该 MAC（无论成功失败），失败后本轮不再重复邀约；
     *  - 下次真正连上后 rememberCurrentClientAsync() 会清掉失败标记。
     */
    @SuppressLint("MissingPermission")
    fun inviteRecentPeerOnce(): Boolean {
        val prefs = p2pPrefs()
        val mac = prefs.getString(KEY_LAST_PEER_MAC, "")?.trim().orEmpty()
        if (mac.isBlank()) {
            onLog("[Carbit/P2P] 没有最近连接设备记录，跳过主动邀约")
            return false
        }
        val failed = prefs.getString(KEY_RECENT_INVITE_FAILED_MAC, "")?.trim().orEmpty()
        if (failed.equals(mac, ignoreCase = true)) {
            onLog("[Carbit/P2P] 最近设备 $mac 上次主动邀约已失败，不再重复邀约")
            return false
        }
        if (runCatching { p2pClientCount(800) }.getOrDefault(0) > 0) {
            onLog("[Carbit/P2P] 组内已有客户端，无需主动邀约")
            return false
        }
        val mgr = p2pManager ?: return false
        val ch = p2pChannel ?: return false
        // 先标记已尝试，保证失败后不再重复
        prefs.edit().putString(KEY_RECENT_INVITE_FAILED_MAC, mac).apply()
        var peers = requestPeersList(1500)
        var target = peers.firstOrNull { it.deviceAddress.equals(mac, ignoreCase = true) }
        if (target == null) {
            onLog("[Carbit/P2P] 最近设备 $mac 不在 peers，discover 后再找一次")
            runCatching { mgr.discoverPeers(ch, null) }
            try { Thread.sleep(2500) } catch (_: InterruptedException) {}
            peers = requestPeersList(2000)
            target = peers.firstOrNull { it.deviceAddress.equals(mac, ignoreCase = true) }
        }
        if (target == null) {
            onLog("[Carbit/P2P] 主动邀约失败：未发现最近设备 $mac，之后不再重复邀约")
            return false
        }
        val okFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val okLatch = java.util.concurrent.CountDownLatch(1)
        val cfg = WifiP2pConfig().apply {
            deviceAddress = target.deviceAddress
            @Suppress("DEPRECATION")
            groupOwnerIntent = 15
        }
        runCatching {
            mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    okFlag.set(true)
                    okLatch.countDown()
                    onLog("[Carbit/P2P] 已向最近设备发出主动邀约 -> ${target.deviceAddress} (${target.deviceName})")
                }

                override fun onFailure(reason: Int) {
                    okLatch.countDown()
                    onLog("[Carbit/P2P] 主动邀约失败 ${target.deviceAddress} (${target.deviceName}) reason=$reason，之后不再重复邀约")
                }
            })
        }.onFailure { okLatch.countDown() }
        runCatching { okLatch.await(3000, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return okFlag.get()
    }

    /** P2P 网卡（p2p0）地址；GO 通常是 192.168.49.1 */
    fun getP2pIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return getLocalIpv4()
            val p2pAddrs = ArrayList<String>()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                val isP2p = iface.name?.startsWith("p2p", ignoreCase = true) == true
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && isP2p) {
                        addr.hostAddress?.let { p2pAddrs += it }
                    }
                }
            }
            p2pAddrs.firstOrNull() ?: getLocalIpv4()
        } catch (_: Throwable) {
            getLocalIpv4()
        }
    }

    private fun getLocalIpv4(): String? {
        return try {
            val candidates = ArrayList<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { candidates += it }
                    }
                }
            }
            candidates.firstOrNull { it.startsWith("192.168.") }
                ?: candidates.firstOrNull { it.startsWith("10.") || it.startsWith("172.") }
                ?: candidates.firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    fun channelToFreq(ch: Int): Int = when {
        ch == 14 -> 2484
        ch > 14 -> 5000 + ch * 5
        else -> 2407 + ch * 5
    }

    fun stop() {
        releaseGroup("stop")
        p2pGoMode = false
    }
}