package com.carhub.easyconn

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.security.MessageDigest

/**
 * 亿连（EasyConn / CarbitLink）车机侧独立入口的总控。
 *
 * 与 CarLink（领克 ICCOA 接收端）完全并列、互不依赖：
 *  - 会话服务 10930 / 反连 10922 PXC / 10921 CTRL / 10920 DataSocket（[CarbitSessionServer]）
 *  - 扫码连接：Wi-Fi Direct GO（[CarbitP2pGo]），支持 2.4GHz / 5GHz 频段切换
 *  - 热点连接：[CarbitHotspot] 车机开热点，或复用已有的手机热点 / 局域网
 *  - mDNS 公告（[EasyConnAdvertiser] + [P2pMdnsResponder]）
 *  - 蓝牙握手（[CarbitBtSdpServer]）
 */
class EasyConnManager(
    private val context: Context,
    private val onJpeg: ((ByteArray) -> Unit)? = null,
    private val onVideoPacket: ((ByteArray) -> Unit)? = null,
    private val onLog: (String) -> Unit,
    private val onAudioStart: ((String) -> Unit)? = null,
    private val onAudioData: ((ByteArray) -> Unit)? = null,
    private val onAudioStop: (() -> Unit)? = null,
    private val onHotspotState: ((HotspotState) -> Unit)? = null,
    private val onSessionEnd: (() -> Unit)? = null,
    private val onSessionStart: (() -> Unit)? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val carbitServer = CarbitSessionServer(
        context, { onLog(it) }, onJpeg, onVideoPacket, onAudioStart, onAudioData, onAudioStop,
        onSessionEnd = onSessionEnd,
        onSessionStart = onSessionStart,
    ).also {
        // 亿连手机端会用「二维码 sn/huid」去比对 clientInfo 的 uuid/licenseId，
        // 这两个值在这里一次性注入，保证码与帧永远一致。
        it.carUuid = carbitUuid()
        it.carLicenseId = carbitHuid()
    }
    private val carbitAdvertiser = EasyConnAdvertiser(context) { onLog(it) }
    /** P2P 上的原生 mDNS 公告器：把 A 记录锁到 p2p 网卡地址，逼手机会话走 P2P */
    private val carbitP2pMdns = P2pMdnsResponder { onLog(it) }
    private val carbitP2p = CarbitP2pGo(context) { onLog(it) }
    /** 车机热点：与 P2P 互斥，由 Activity 按当前连接模式显式启停 */
    @Volatile
    var hotspotState: HotspotState = HotspotState()
        private set
    private val carbitHotspot = CarbitHotspot(
        context,
        { onLog(it) },
        { st ->
            hotspotState = st
            if (st.active) {
                // 热点网卡就绪后再公告一次，TXT 的 ip 才是车机热点地址（192.168.43.1 等）
                mainHandler.postDelayed({ runCatching { republishAdvertiser("hotspot-ready") } }, 500L)
            }
            onHotspotState?.invoke(st)
        },
    )
    /**
     * 亿连扫码的蓝牙握手端（SDP UUID 9f03b326-…）：手机扫码后先用经典蓝牙 RFCOMM 连过来，
     * 问「连接类型」再问「Wi-Fi Direct 信息」，拿到车机 P2P 名/MAC 才去自动入组。
     */
    private val carbitBt = CarbitBtSdpServer(
        onLog = { onLog(it) },
        p2pInfo = { ensureP2pForQr() },
        sessionPort = { carbitPort() },
        huid = { carbitHuid() },
    )

    /** 读 carbit.cfg 的单个键（免重编热调） */
    private fun carbitCfg(key: String, def: String): String =
        runCatching {
            CarbitSessionServer.readCfg(context)[key]?.firstOrNull()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: def

    /** 起会话服务（mDNS 发布 + 蓝牙握手），幂等 */
    fun startCore(): Int {
        val port = carbitServer.start()
        try {
            if (port > 0 && carbitCfg("mdns", "1") != "0") {
                carbitAdvertiser.start(
                    port = port,
                    carName = carbitHuname(),
                    huid = carbitHuid(),
                    ecName = "EC_MIRROR_9001",
                )
            }
            carbitBt.start()
        } catch (t: Throwable) {
            onLog("[Carbit] 启动异常 ${t.javaClass.simpleName}: ${t.message}")
        }
        return port
    }

    /**
     * 车机自己当 Wi-Fi Direct GO，返回组信息给出码。会阻塞，别在主线程调。
     * @param band "24"=2.4GHz（默认，CarWith 兼容），"5"=5GHz（ch149）
     */
    fun ensureP2pForQr(band: String = carbitP2p.requestedBand): P2pGroupInfo? {
        return try {
            if (hotspotState.active || hotspotState.starting) {
                onLog("[Carbit] 热点占用 Wi-Fi 芯片，先关闭车机热点再建 Wi-Fi 直连")
                runCatching { carbitHotspot.stop() }
            }
            carbitP2p.setBand(band)
            val info = carbitP2p.start()
            if (info != null && info.ssid.isBlank()) {
                onLog("[Carbit/P2P] GO 建组返回了空 SSID（可能被切热点/系统拆组干扰）-> 丢弃并清理")
                runCatching { carbitP2p.releaseGroup("bad-group") }
                return null
            }
            if (info != null) {
                // GO 起来后 p2p0 才有地址：按需重发 mDNS，把 TXT 的 ip 换成 192.168.49.1
                runCatching {
                    if (carbitCfg("mdns", "1") != "0") republishAdvertiser("p2p-go-ready")
                }
                // 关键：NsdManager 的 A 记录绑在 wlan0，手机拿到 192.168.1.x 就会绕过 P2P 走 LAN。
                // 这里在 p2p 网卡上自己公告一份 A=192.168.49.1 的 DNS-SD，把手机会话锁进 P2P。
                runCatching {
                    carbitP2pMdns.start(
                        p2pIp = carbitAdvertiser.localIpv4(),
                        port = carbitServer.listeningPort.takeIf { it > 0 } ?: 10930,
                        carName = carbitHuname(),
                        huid = carbitHuid(),
                        ecName = "EC_MIRROR_9001",
                    )
                }
            }
            info
        } catch (t: Throwable) {
            onLog("[Carbit/P2P] 启动异常 ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 停止当前 P2P GO、P2P 专用 mDNS（切到热点 / 切频段前调用） */
    fun stopP2p() {
        runCatching { carbitP2pMdns.stop() }
        runCatching { carbitP2p.releaseGroup("stop-p2p") }
    }

    /** 开启车机热点（会先停 P2P，二者共用射频互斥） */
    fun startHotspot() {
        stopP2p()
        carbitHotspot.start()
    }

    fun stopHotspot() {
        carbitHotspot.stop()
    }

    /** 重新发布 NsdManager mDNS（热点 / 局域网就绪后刷新 TXT 里的 IP） */
    fun republishAdvertiser(reason: String = "refresh") {
        // 热点模式必须能被同一热点下的手机通过 mDNS 发现，不受 carbit.cfg mdns 开关影响；
        // P2P 模式仍尊重 mdns 开关（默认由 P2pMdnsResponder 锁 p2p 网卡地址）。
        val force = reason.startsWith("hotspot") || reason.startsWith("phone-hotspot") || reason == "manual"
        if (!force && carbitCfg("mdns", "1") == "0") return
        val port = carbitPort()
        if (port <= 0) return
        carbitAdvertiser.start(
            port = port,
            carName = carbitHuname(),
            huid = carbitHuid(),
            ecName = "EC_MIRROR_9001",
        )
        onLog("[Carbit] mDNS 重新发布($reason)，ip=${carbitAdvertiser.localIpv4()}")
    }

    /** 亿连会话端口：服务已起就是实际绑定端口，否则给首选端口 */
    fun carbitPort(): Int = if (carbitServer.listeningPort > 0) carbitServer.listeningPort else 10930

    companion object {
        /**
         * 当前活着的管理器的「真停掉」入口：公共无线协调器 [io.github.gcbond.openhc.common.WirelessResourceHub]
         * 从另一端切过来时调它，停热点、拆 P2P、停蓝牙 SDP 与会话。由 [ui.EasyConnActivity] 赋值、离开时清空。
         */
        @Volatile
        var activeStop: (() -> Unit)? = null

        /** 真实设备名：优先系统设备名/蓝牙名/市场名，最后才回退 Build.MODEL（避免显示 2307BRPDCC 这种型号代号） */
        fun readRealDeviceName(ctx: Context): String {
            val resolver = ctx.applicationContext.contentResolver
            val candidates = ArrayList<String?>()
            candidates += runCatching {
                android.provider.Settings.Global.getString(resolver, android.provider.Settings.Global.DEVICE_NAME)
            }.getOrNull()
            candidates += runCatching {
                android.provider.Settings.Secure.getString(resolver, "bluetooth_name")
            }.getOrNull()
            candidates += runCatching {
                val sp = Class.forName("android.os.SystemProperties")
                val get = sp.getMethod("get", String::class.java)
                get.invoke(null, "ro.product.marketname") as? String
            }.getOrNull()
            candidates += runCatching { android.os.Build.MODEL }.getOrNull()
            return candidates.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty().ifBlank { "CarHub" }
        }
    }

    /** 亿连 TXT 的 huname / 界面「设备名称」：统一使用真实设备名 */
    fun carbitHuname(): String = readRealDeviceName(context)

    /** 稳定 4 位车机 uuid（= 二维码 `sn`，也写进 clientInfo.uuid 供手机端比对） */
    fun carbitUuid(): String = carbitHuid().take(4).uppercase()

    /** 32 位十六进制设备 UUID（亿连 TXT 的 huid 字段 / clientInfo.licenseId），由 ANDROID_ID 派生，跨次启动稳定 */
    fun carbitHuid(): String {
        val seed = try {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID,
            ) ?: ""
        } catch (t: Throwable) {
            ""
        }
        // 种子沿用原值，升级后 HUID/SN 不变，手机端已记下的车机信息继续有效
        val base = (seed + "|carlink-carbit").toByteArray(Charsets.UTF_8)
        val digest = try {
            MessageDigest.getInstance("MD5").digest(base)
        } catch (t: Throwable) {
            ByteArray(16)
        }
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 异步查询当前 GO 组内的手机客户端数（投屏中用于尽早发现手机掉线，回调在主线程） */
    fun requestP2pClientCount(cb: (Int) -> Unit) = carbitP2p.requestClientCount(cb)

    /** 强制结束当前亿连会话（P2P 客户端消失时调用），内部会走 onSessionEnd → 界面回扫码页 */
    fun abortSession(reason: String) = carbitServer.abortSession(reason)

    /** 发一次触摸事件到手机的 PXCForRV 通道（像素坐标为镜像帧坐标系） */
    fun sendTouch(action: Int, x: Int, y: Int): Boolean = carbitServer.sendTouchEvent(action, x, y)
    fun sendCtrlTouch(action: Int, x: Int, y: Int, slot: Int): Boolean = carbitServer.sendCtrlTouch(action, x, y, slot)

    /** H.264 解码出实际画面宽高后同步给手机端（MIRROR_START 触摸坐标基准） */
    fun updateMirrorSize(w: Int, h: Int) = carbitServer.updateMirrorSize(w, h)

    fun stop() {
        runCatching { carbitHotspot.stop() }
        runCatching { carbitAdvertiser.stop() }
        runCatching { carbitP2pMdns.stop() }
        runCatching { carbitServer.stop() }
        runCatching { carbitBt.stop() }
        runCatching { carbitP2p.stop() }
    }
}