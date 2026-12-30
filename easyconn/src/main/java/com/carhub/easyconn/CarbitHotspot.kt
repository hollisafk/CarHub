package com.carhub.easyconn

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface

/** 车机热点当前状态，给亿连热点连接页展示。 */
data class HotspotState(
    val active: Boolean = false,
    val starting: Boolean = false,
    val ssid: String = "",
    val passphrase: String = "",
    val ip: String = "",
    val error: String? = null,
)

/**
 * 亿连独立入口的「车机热点」（SoftAP）实现，与 CarLink 模块完全无关。
 *
 * - Android 8.0+ 优先走公开 API `startLocalOnlyHotspot`（不需要系统签名，也不需要改系统热点配置）；
 * - 旧系统 / LocalOnlyHotspot 被 OEM 禁用时，反射 `setWifiApEnabled` 兜底；
 * - 启动后把实际 SSID/密码/IP 回调给 UI，由 UI 展示并生成热点扫码二维码；
 * - 与 Wi-Fi Direct GO 共用一颗 Wi-Fi 芯片，二者互斥，由 [EasyConnManager] 负责先停另一个。
 */
class CarbitHotspot(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onState: (HotspotState) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var state = HotspotState()
    private var reservation: Any? = null
    private var legacyConfig: WifiConfiguration? = null
    private var legacyActive = false
    private var starting = false
    /** 每次 start/stop 递增，用来取消旧的热点 IP 轮询回调 */
    private var gen = 0
    private val ssid: String = "CarHub-EC-" + stableTail()
    private val passphrase: String = "carhub" + stableTail()

    fun currentState(): HotspotState = state

    private fun stableTail(): String {
        val seed = runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
        }.getOrDefault("")
        val h = (seed + "|easyconn-ap").hashCode()
        return Integer.toHexString(h).padStart(4, '0').takeLast(4).uppercase()
    }

    private fun emit(s: HotspotState) {
        state = s
        mainHandler.post { runCatching { onState(s) } }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (state.active || starting) {
            onLog("[Carbit/HOTSPOT] 热点已在运行/启动中，跳过重复请求")
            onState(state)
            return
        }
        starting = true
        val myGen = ++gen
        emit(HotspotState(starting = true, ssid = ssid, passphrase = passphrase))
        onLog("[Carbit/HOTSPOT] 正在开启车机热点 ssid=$ssid")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (tryStartLocalOnlyHotspot(myGen)) return
        }
        startLegacySoftAp(myGen)
    }

    @TargetApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun tryStartLocalOnlyHotspot(myGen: Int): Boolean {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm == null) {
                starting = false
                onLog("[Carbit/HOTSPOT] WifiManager 不可用")
                false
            } else {
                val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        if (myGen != gen) {
                            runCatching { res.close() }
                            return
                        }
                        reservation = res
                        legacyActive = false
                        var cfgSsid: String? = null
                        var cfgPsk: String? = null
                        if (Build.VERSION.SDK_INT >= 30) {
                            runCatching {
                                val softAp = res.javaClass.getMethod("getSoftApConfiguration").invoke(res)
                                if (softAp != null) {
                                    cfgSsid = softAp.javaClass.getMethod("getSsid").invoke(softAp) as? String
                                    cfgPsk = softAp.javaClass.getMethod("getPassphrase").invoke(softAp) as? String
                                }
                            }
                        }
                        if (cfgSsid.isNullOrBlank() || cfgPsk.isNullOrBlank()) {
                            runCatching {
                                @Suppress("DEPRECATION")
                                val cfg = res.wifiConfiguration
                                @Suppress("DEPRECATION")
                                if (cfgSsid.isNullOrBlank()) cfgSsid = cfg?.SSID
                                @Suppress("DEPRECATION")
                                if (cfgPsk.isNullOrBlank()) cfgPsk = cfg?.preSharedKey
                            }
                        }
                        val realSsid = cfgSsid?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() } ?: ssid
                        val realPsk = cfgPsk?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() } ?: passphrase
                        onLog("[Carbit/HOTSPOT] LocalOnlyHotspot 已回调 ssid=$realSsid，等待热点网卡 ap0 分配 IP")
                        resolveHotspotIpAndActivate(myGen, realSsid, realPsk, legacy = false, attempt = 0)
                    }

                    override fun onStopped() {
                        if (myGen != gen) return
                        if (reservation != null) {
                            onLog("[Carbit/HOTSPOT] 车机热点已关闭")
                        }
                        reservation = null
                        starting = false
                        emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase))
                    }

                    override fun onFailed(reason: Int) {
                        if (myGen != gen) return
                        starting = false
                        reservation = null
                        onLog("[Carbit/HOTSPOT] LocalOnlyHotspot 启动失败 reason=$reason，尝试旧版 SoftAP")
                        startLegacySoftAp(myGen)
                    }
                }
                wm.startLocalOnlyHotspot(callback, mainHandler)
                true
            }
        } catch (t: Throwable) {
            starting = false
            onLog("[Carbit/HOTSPOT] LocalOnlyHotspot 不可用 ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLegacySoftAp(myGen: Int) {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm == null) {
                starting = false
                emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase, error = "系统 WifiManager 不可用"))
                return
            }
            val cfg = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$passphrase\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                allowedProtocols.clear()
                allowedProtocols.set(WifiConfiguration.Protocol.RSN)
                allowedPairwiseCiphers.clear()
                allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP)
                allowedGroupCiphers.clear()
                allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP)
            }
            legacyConfig = cfg
            runCatching {
                WifiManager::class.java.getMethod("setWifiApConfiguration", WifiConfiguration::class.java)
                    .invoke(wm, cfg)
            }.onFailure { onLog("[Carbit/HOTSPOT] setWifiApConfiguration 失败 ${it.javaClass.simpleName}") }
            val set = runCatching {
                WifiManager::class.java.getMethod(
                    "setWifiApEnabled",
                    WifiConfiguration::class.java,
                    Boolean::class.javaPrimitiveType,
                ).invoke(wm, cfg, true) as? Boolean
            }.getOrNull()
            onLog("[Carbit/HOTSPOT] setWifiApEnabled -> $set")
            if (set == true) {
                legacyActive = true
                pollLegacyHotspot(wm, myGen, 0)
            } else {
                starting = false
                emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase, error = "当前系统不允许 App 直接开启热点，请改用「扫码连接」或「Wi-Fi 直连」"))
            }
        } catch (t: Throwable) {
            starting = false
            onLog("[Carbit/HOTSPOT] 旧版 SoftAP 启动异常 ${t.javaClass.simpleName}: ${t.message}")
            emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase, error = "车机热点启动失败：${t.message}"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollLegacyHotspot(wm: WifiManager, myGen: Int, attempt: Int) {
        if (myGen != gen) return
        val apState = runCatching {
            WifiManager::class.java.getMethod("getWifiApState").invoke(wm) as? Int ?: -1
        }.getOrDefault(-1)
        if (apState == 13) {
            resolveHotspotIpAndActivate(myGen, ssid, passphrase, legacy = true, attempt = 0)
            return
        }
        if (attempt < 10) {
            mainHandler.postDelayed({ pollLegacyHotspot(wm, myGen, attempt + 1) }, 400L)
        } else {
            starting = false
            legacyActive = false
            emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase, error = "车机热点启动超时（apState=$apState）"))
        }
    }

    fun stop() {
        gen++
        starting = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val res = reservation
            reservation = null
            if (res != null) {
                runCatching { res.javaClass.getMethod("close").invoke(res) }
                    .onFailure { onLog("[Carbit/HOTSPOT] 关闭 LocalOnlyHotspot 失败 ${it.message}") }
            }
        }
        if (legacyActive) {
            runCatching {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    WifiManager::class.java.getMethod(
                        "setWifiApEnabled",
                        WifiConfiguration::class.java,
                        Boolean::class.javaPrimitiveType,
                    ).invoke(wm, legacyConfig, false)
                }
            }.onFailure { onLog("[Carbit/HOTSPOT] 关闭旧版热点失败 ${it.message}") }
            legacyActive = false
        }
        onLog("[Carbit/HOTSPOT] 已请求关闭车机热点")
        emit(HotspotState(active = false, ssid = ssid, passphrase = passphrase))
    }

    /**
     * LocalOnlyHotspot 回调时热点网卡 ap0 可能还没拿到地址；主线程不能 sleep，
     * 所以异步轮询：优先 ap/swlan/softap 网卡，等约 1.2s 仍没有再看 wlan 网卡，
     * 绝不拿 ccmni/rmnet（蜂窝）或旧 LAN 地址冒充热点 IP。
     */
    private fun resolveHotspotIpAndActivate(
        myGen: Int,
        ssidValue: String,
        pskValue: String,
        legacy: Boolean,
        attempt: Int,
    ) {
        if (myGen != gen) return
        val apIp = ifaceIpv4 { name ->
            name.startsWith("ap", ignoreCase = true) ||
                name.startsWith("swlan", ignoreCase = true) ||
                name.startsWith("softap", ignoreCase = true)
        }
        val wlanIp = if (attempt >= 4) ifaceIpv4 { name -> name.startsWith("wlan", ignoreCase = true) } else null
        val ip = apIp ?: wlanIp
        if (ip == null && attempt < 14) {
            mainHandler.postDelayed({
                resolveHotspotIpAndActivate(myGen, ssidValue, pskValue, legacy, attempt + 1)
            }, 300L)
            return
        }
        val finalIp = ip ?: "192.168.43.1"
        starting = false
        onLog(
            "[Carbit/HOTSPOT] 车机热点已开启(${if (legacy) "legacy" else "LocalOnlyHotspot"}) " +
                "ssid=$ssidValue ip=$finalIp"
        )
        emit(HotspotState(active = true, ssid = ssidValue, passphrase = pskValue, ip = finalIp))
    }

    private fun ifaceIpv4(predicate: (String) -> Boolean): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                if (!predicate(name)) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) return ip
                    }
                }
            }
            null
        } catch (t: Throwable) {
            onLog("[Carbit/HOTSPOT] 读取热点网卡 IP 失败 ${t.message}")
            null
        }
    }
}
