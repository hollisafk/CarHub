package com.lynkco.carlink.protocol
import io.github.gcbond.openhc.common.CarHubPrefs

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/**
 * Dual-band (5GHz / 2.4GHz) wireless transport for Lynk&Co 820A and Android test hosts:
 * - On platform-signed Lynk&Co 820A: reads and reuses the already-running SoftAP (type=2)
 *   without ever modifying or restarting it (preserves ADB & car network).
 * - On non-platform hosts (e.g. Samsung test phone) or P2P mode: creates a standard
 *   Wi-Fi Direct GO group (type=1) via WifiP2pManager and shares its real SSID/passphrase.
 */
class Wifi24gTransport(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    private val random = SecureRandom()

    @Volatile
    var ssid: String = "DIRECT-ICCOA-LynkCo"
        private set

    @Volatile
    var passphrase: String = loadOrCreateSoftApPassphrase()
        private set

    @Volatile
    var channel: Int = 149 // Default 5GHz CH 149 (5745 MHz)
        private set

    /** 2.4GHz fallback channel used when 5GHz SoftAP is unavailable on Android 5.1 */
    @Volatile
    private var fallbackChannel24g: Int = 6

    /** True when the legacy 5GHz-first attempt failed and we degraded to 2.4GHz */
    @Volatile
    var degradedTo24g: Boolean = false
        private set

    @Volatile
    var connectType: Int = 2 // 1 = Wi-Fi P2P, 2 = SoftAP
        private set

    @Volatile
    var p2pOwnerMac: String? = null
        private set

    @Volatile
    var transportReady: Boolean = false
        private set

    private val mainHandler = android.os.Handler(Looper.getMainLooper())
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    @Volatile
    private var lastP2pAttemptAt = 0L
    @Volatile
    private var localOnlyHotspotBssid: String? = null
    private var localOnlyHotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var localOnlyHotspotCallback: WifiManager.LocalOnlyHotspotCallback? = null
    @Volatile
    private var localOnlyHotspotStarting: Boolean = false
    @Volatile
    private var tetheringStarting: Boolean = false

    /** 本端是否通过 startTethering 拉起了系统软 AP；释放时只关自己开的，不碰车机原本就有的热点。 */
    @Volatile
    private var systemSoftApStarted: Boolean = false

    init {
        // Android 5.1: 5GHz-first with automatic 2.4GHz fallback (see setupLegacyTransport).
        // channel=149 is the preferred value; the real channel is resolved during setup.
    }

    fun ensureTransportReady(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ) {
        if (!transportReady) {
            setupTransport(carName, mode, preferredChannel)
        } else {
            if (connectType == 2) {
                refreshRunningSoftApConfig(preferredChannel)
            }
            onLog("ensureTransportReady: transport already ready (ssid=$ssid type=$connectType ch=$channel)")
        }
    }

    @Synchronized
    fun reconfigure(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ): Boolean {
        onLog("reconfigure(mode=$mode, name=$carName, preferredChannel=$preferredChannel)")
        transportReady = false
        return setupTransport(carName, mode, preferredChannel)
    }

    /**
     * Configures wireless transport according to user-selected [mode] (SOFTAP_AND_P2P / SOFTAP_ONLY / P2P_ONLY).
     */
    fun setupTransport(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ): Boolean {
        // 安全信道：5G 只认 149/153/157/161/165（CH36/5180 会被车机 P2P 驱动拒绝），2.4G 只认 1..11。
        val safeChannel = VendorCompatPolicy.selectSafeOperatingChannel(preferredChannel)
        if (safeChannel != preferredChannel) {
            onLog("preferredChannel=$preferredChannel 不在安全信道集合 -> 改用 ch=$safeChannel")
        }
        onLog("setupTransport(mode=$mode, name=$carName, preferredChannel=$safeChannel, sdk=${Build.VERSION.SDK_INT})")
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1) {
            return setupLegacyTransport(carName, safeChannel)
        }
        return when (mode) {
            com.lynkco.carlink.config.WirelessMode.P2P_ONLY -> {
                onLog("WirelessMode=P2P_ONLY -> starting Wi-Fi Direct P2P GO")
                startWifiP2pGroup()
                false
            }
            com.lynkco.carlink.config.WirelessMode.SOFTAP_ONLY -> {
                val ok = attachExistingSoftAp(carName, safeChannel, allowP2pFallback = false)
                if (!ok) {
                    onLog("WirelessMode=SOFTAP_ONLY -> existing SoftAP unavailable (P2P fallback disabled)")
                }
                ok
            }
            com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P -> {
                attachExistingSoftAp(carName, safeChannel, allowP2pFallback = true)
            }
        }
    }

    /**
     * Android 5.1 legacy transport policy: prefer 5GHz, degrade to 2.4GHz automatically.
     *
     * Public Wi-Fi P2P APIs on API 22 cannot choose a 5GHz GO channel, so 5GHz is attempted
     * through the system SoftAP path (reuse an existing 5G SoftAP, or start apBand=1/ch149).
     * If that fails or no 5GHz SoftAP is available, we fall back to a 2.4GHz P2P GO group
     * and report the real 2.4GHz frequency to phones over BLE.
     */
    private fun setupLegacyTransport(carName: String, preferredChannel: Int): Boolean {
        fallbackChannel24g = if (preferredChannel in 1..14) preferredChannel else 6
        degradedTo24g = false
        if (preferredChannel > 14) {
            onLog("Android 5.1 5GHz-first: preferred ch=$preferredChannel, fallback 2.4GHz ch=$fallbackChannel24g")
            val softApOk = try {
                attachExistingSoftAp(carName, preferredChannel, allowP2pFallback = false)
            } catch (t: Throwable) {
                onLog("5GHz SoftAP attempt threw ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            if (softApOk && transportReady) {
                degradedTo24g = channel <= 14
                onLog("5GHz-first path ready: ssid=$ssid ch=$channel freq=${channelToFreq(channel)} type=$connectType degraded=$degradedTo24g")
                return false
            }
            degradedTo24g = true
            onLog("5GHz SoftAP unavailable -> degraded to 2.4GHz Wi-Fi P2P GO (ch=$fallbackChannel24g)")
        } else {
            degradedTo24g = true
            onLog("Android 5.1 2.4GHz preferred (ch=$fallbackChannel24g) -> Wi-Fi P2P GO")
        }
        channel = fallbackChannel24g
        connectType = 1
        startWifiP2pGroup()
        return false
    }

    /**
     * Reads and reuses the head-unit's already-running SoftAP without ever modifying or restarting it.
     * Falls back to standard Wi-Fi Direct (P2P GO) when [allowP2pFallback] is true.
     */
    @Synchronized
    fun attachExistingSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean = true,
    ): Boolean {
        if (transportReady) {
            onLog("attachExistingSoftAp: transport already ready (ssid=$ssid type=$connectType ch=$channel) -> skip")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager == null) {
            onLog("attachExistingSoftAp: WifiManager unavailable")
        }
        if (wifiManager != null) {
            try {
                val apState = (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
                val existingCfg = try {
                    @Suppress("DEPRECATION")
                    WifiManager::class.java.getMethod("getWifiApConfiguration")
                        .invoke(wifiManager) as? WifiConfiguration
                } catch (t: Throwable) {
                    val c = t.cause ?: t
                    onLog("Legacy getWifiApConfiguration unavailable (${c.javaClass.simpleName}: ${c.message})")
                    null
                }
                var modernOk = false
                var modernSsid: String? = null
                var modernPsk: String? = null
                var modernChannel = 0
                var modernBand = 0
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    try {
                        val softApCfg = WifiManager::class.java.getMethod("getSoftApConfiguration")
                            .invoke(wifiManager)
                        if (softApCfg != null) {
                            modernSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                            modernPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                            modernChannel = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                            modernBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                            modernOk = !modernSsid.isNullOrEmpty()
                            onLog("attachExistingSoftAp: SoftApConfiguration ssid=$modernSsid psk=${if (modernPsk.isNullOrEmpty()) "-" else "***"} ch=$modernChannel band=$modernBand")
                        }
                    } catch (t: Throwable) {
                        val c = t.cause ?: t
                        onLog("SoftApConfiguration read failed (${c.javaClass.simpleName}: ${c.message})")
                    }
                }
                onLog("attachExistingSoftAp: apState=$apState existingCfg=${existingCfg != null} modernCfg=$modernOk")

                if (apState == 13 && (existingCfg != null || modernOk)) {
                    if (modernOk) {
                        val validPsk = !modernPsk.isNullOrEmpty() && modernPsk.trim().removeSurrounding("\"").length >= 8
                        if (validPsk) {
                            applyModernSoftApConfig(modernSsid!!, modernPsk, modernChannel, modernBand, preferredChannel)
                            connectType = 2
                            transportReady = true
                            val ip = getLocalIpv4() ?: "192.168.5.1"
                            onLog("Reusing existing SoftAP (modern API): SSID=$ssid band=${if (channel > 14) "5G" else "2.4G"} ch=$channel freq=${channelToFreq(channel)} IP=$ip")
                            return true
                        }
                        onLog("Existing SoftAP (modern API) has empty/invalid WPA2 PSK -> recreating with WPA2-PSK")
                    } else if (existingCfg != null) {
                        @Suppress("DEPRECATION")
                        val legacyPsk = existingCfg.preSharedKey?.trim()?.removeSurrounding("\"").orEmpty()
                        if (legacyPsk.length >= 8) {
                            applyLegacySoftApConfig(existingCfg, preferredChannel)
                            connectType = 2
                            transportReady = true
                            val ip = getLocalIpv4() ?: "192.168.5.1"
                            onLog("Reusing existing SoftAP (no restart): SSID=$ssid band=${if (channel > 14) "5G" else "2.4G"} ch=$channel freq=${channelToFreq(channel)} IP=$ip")
                            return true
                        }
                        onLog("Existing SoftAP is OPEN (no WPA2-PSK password, rejected by ICCOA phones) -> recreating SoftAP with WPA2-PSK")
                        if (recreateSystemSoftAp(carName, preferredChannel, allowP2pFallback)) {
                            return true
                        }
                    }
                }
            } catch (t: Throwable) {
                onLog("SoftAP read unavailable (${t.javaClass.simpleName}: ${t.message})")
            }
        }

        // Borrowed from UCarHu WifiApService.oldStartSoftAp(): start system tethered SoftAP via
        // WifiManager.setWifiApConfiguration + IConnectivityManager.startTethering on platform-signed head units.
        if (startSystemSoftAp(carName, preferredChannel, allowP2pFallback)) {
            return true
        }

        // Fallback to LocalOnlyHotspot when platform tethering API is unavailable.
        if (startLocalOnlyHotspot(preferredChannel, allowP2pFallback)) {
            return true
        }
        if (allowP2pFallback) {
            onLog("SoftAP not active -> falling back to Wi-Fi P2P GO")
            startWifiP2pGroup()
        }
        return false
    }

    @Synchronized
    private fun refreshRunningSoftApConfig(preferredChannel: Int) {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        try {
            val apState = (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
            if (apState != 13) return
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val softApCfg = try {
                    WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wifiManager)
                } catch (_: Throwable) {
                    null
                }
                if (softApCfg != null) {
                    val mSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                    val mPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                    val mCh = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                    val mBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                    if (!mSsid.isNullOrEmpty()) {
                        applyModernSoftApConfig(mSsid, mPsk, mCh, mBand, preferredChannel)
                        return
                    }
                }
            }
            @Suppress("DEPRECATION")
            val legacyCfg = WifiManager::class.java.getMethod("getWifiApConfiguration")
                .invoke(wifiManager) as? WifiConfiguration
            if (legacyCfg != null) {
                applyLegacySoftApConfig(legacyCfg, preferredChannel)
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyModernSoftApConfig(
        modernSsid: String,
        modernPsk: String?,
        modernChannel: Int,
        modernBand: Int,
        preferredChannel: Int,
    ) {
        ssid = modernSsid.trim().removeSurrounding("\"")
        passphrase = modernPsk?.trim()?.removeSurrounding("\"").orEmpty()
        channel = when {
            modernChannel > 0 -> modernChannel
            modernBand == 2 -> 149
            else -> preferredChannel
        }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacySoftApConfig(legacyCfg: WifiConfiguration, preferredChannel: Int) {
        val existingSsid = legacyCfg.SSID?.trim()?.removeSurrounding("\"")
        val existingPsk = legacyCfg.preSharedKey?.trim()?.removeSurrounding("\"")
        val isOpen = legacyCfg.allowedKeyManagement != null &&
            legacyCfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE) &&
            !legacyCfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) &&
            !legacyCfg.allowedKeyManagement.get(4)
        if (!existingSsid.isNullOrEmpty()) ssid = existingSsid
        if (!existingPsk.isNullOrEmpty()) {
            passphrase = existingPsk
        } else if (isOpen) {
            passphrase = ""
        }
        var apBand = 0
        try {
            apBand = WifiConfiguration::class.java.getDeclaredField("apBand").getInt(legacyCfg)
            val ch = WifiConfiguration::class.java.getDeclaredField("apChannel").getInt(legacyCfg)
            channel = if (ch > 0) ch else if (apBand == 1) 149 else preferredChannel
        } catch (_: Throwable) {
            // API 22 的 WifiConfiguration 里根本没有 apBand/apChannel，频段读不出来，
            // 只能按车机当前配置给出的首选信道回报给手机。
            channel = if (apBand == 1) 149 else preferredChannel
            onLog("SoftAP band/channel unreadable on API ${android.os.Build.VERSION.SDK_INT} -> report preferred ch=$channel")
        }
    }

    @Synchronized
    private fun recreateSystemSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
    ): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 30) return false
        if (tetheringStarting) {
            onLog("recreateSystemSoftAp already in progress -> skip duplicate request")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        return try {
            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return false
            val iCmClass = Class.forName("android.net.IConnectivityManager")
            // 同 startTethering：API 22-29 是 stopTethering(int)，API 30+ 才多出 packageName。
            val stopTethering4 = try {
                iCmClass.getDeclaredMethod(
                    "stopTethering",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
            } catch (_: NoSuchMethodException) {
                null
            }
            val stopTethering1 = if (stopTethering4 == null) {
                iCmClass.getDeclaredMethod("stopTethering", Int::class.javaPrimitiveType)
            } else {
                null
            }
            tetheringStarting = true
            onLog("recreateSystemSoftAp: stopping open SoftAP via stopTethering(${if (stopTethering4 != null) "2-arg" else "1-arg"})")
            if (stopTethering4 != null) {
                stopTethering4.invoke(service, 0, context.packageName)
            } else {
                stopTethering1!!.invoke(service, 0)
            }
            pollSoftApStoppedThenStart(wifiManager, carName, preferredChannel, allowP2pFallback, attempt = 0)
            true
        } catch (t: Throwable) {
            tetheringStarting = false
            val c = t.cause ?: t
            onLog("recreateSystemSoftAp failed (${c.javaClass.simpleName}: ${c.message})")
            false
        }
    }

    private fun pollSoftApStoppedThenStart(
        wifiManager: WifiManager,
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
        attempt: Int,
    ) {
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
        if (apState == 11 || attempt >= 8) {
            onLog("recreateSystemSoftAp: stop phase done (apState=$apState attempt=$attempt) -> starting WPA2-PSK SoftAP")
            tetheringStarting = false
            startSystemSoftAp(carName, preferredChannel, allowP2pFallback)
            return
        }
        mainHandler.postDelayed({
            pollSoftApStoppedThenStart(wifiManager, carName, preferredChannel, allowP2pFallback, attempt + 1)
        }, 350L)
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun startSystemSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
    ): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 30) return false
        if (tetheringStarting) {
            onLog("startSystemSoftAp already in progress -> skip duplicate request")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        return try {
            // Ensure country code is set (matches UCarHu WifiApService.oldStartSoftAp)
            try {
                val getCc = WifiManager::class.java.getMethod("getCountryCode")
                val cc = getCc.invoke(wifiManager) as? String
                if (cc.isNullOrEmpty()) {
                    WifiManager::class.java.getMethod("setCountryCode", String::class.java)
                        .invoke(wifiManager, "CN")
                    onLog("startSystemSoftAp: countryCode was null -> set to CN")
                }
            } catch (_: Throwable) {
            }

            // Preserve existing valid SSID/PSK if configured on the head unit; otherwise create DIRECT-ICCOA-*
            val existingCfg = try {
                WifiManager::class.java.getMethod("getWifiApConfiguration")
                    .invoke(wifiManager) as? WifiConfiguration
            } catch (_: Throwable) {
                null
            }
            val cfgSsid = existingCfg?.SSID?.trim()?.removeSurrounding("\"").orEmpty()
            val cfgPsk = existingCfg?.preSharedKey?.trim()?.removeSurrounding("\"").orEmpty()
            val targetSsid = if (cfgSsid.toByteArray(Charsets.UTF_8).size in 9..32) {
                cfgSsid
            } else {
                val suffix = carName.replace(Regex("[^A-Za-z0-9]"), "").take(10).ifEmpty { "LynkCo" }
                "DIRECT-ICCOA-$suffix"
            }
            val targetPsk = if (cfgPsk.length >= 8) cfgPsk else passphrase
            val targetBand = if (preferredChannel > 14) 1 else 0
            val targetChannel = if (preferredChannel in 1..14 || preferredChannel >= 36) preferredChannel else 6

            // Start from the head unit's own AP config when present: API 22 的 WifiConfiguration 没有
            // apBand/apChannel 字段（隐藏字段是 API 23 才加的），频段只能由车机自己的配置决定。
            // 复用原配置对象可以保住厂商塞进去的频段/国家码等字段，只覆盖 SSID / PSK / 加密方式，
            // 这样 5GHz 热点才不会被我们改回 2.4GHz。
            val apCfg = (existingCfg ?: WifiConfiguration()).apply {
                SSID = targetSsid
                preSharedKey = targetPsk
                allowedKeyManagement.clear()
                allowedKeyManagement.set(4) // WifiConfiguration.KeyMgmt.WPA2_PSK
            }
            try {
                WifiConfiguration::class.java.getDeclaredField("apBand").setInt(apCfg, targetBand)
                WifiConfiguration::class.java.getDeclaredField("apChannel").setInt(apCfg, targetChannel)
            } catch (_: Throwable) {
            }
            WifiManager::class.java.getMethod("setWifiApConfiguration", WifiConfiguration::class.java)
                .invoke(wifiManager, apCfg)

            // Disable Wi-Fi STA before enabling SoftAP when not AP+STA coexist (matches UCarHu)
            if (wifiManager.isWifiEnabled) {
                try {
                    wifiManager.isWifiEnabled = false
                } catch (_: Throwable) {
                }
            }

            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return false
            val iCmClass = Class.forName("android.net.IConnectivityManager")
            // Android 5.1 (API 22) - 9 的 AIDL 是 startTethering(int, ResultReceiver, boolean)，
            // 只有 API 30+ 才多出 String packageName 参数。之前只按 4 参反射，5.1 上必然
            // NoSuchMethodException，5GHz 车机热点这条路等于完全走不通。
            val startTethering4 = try {
                iCmClass.getDeclaredMethod(
                    "startTethering",
                    Int::class.javaPrimitiveType,
                    android.os.ResultReceiver::class.java,
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                )
            } catch (_: NoSuchMethodException) {
                null
            }
            val startTethering3 = if (startTethering4 == null) {
                try {
                    iCmClass.getDeclaredMethod(
                        "startTethering",
                        Int::class.javaPrimitiveType,
                        android.os.ResultReceiver::class.java,
                        Boolean::class.javaPrimitiveType,
                    )
                } catch (_: NoSuchMethodException) {
                    null
                }
            } else {
                null
            }
            // Android 4.1–4.4（API 16–20）的 AIDL 只有 2 参 startTethering(int, ResultReceiver)
            val startTethering2 = if (startTethering4 == null && startTethering3 == null) {
                iCmClass.getDeclaredMethod(
                    "startTethering",
                    Int::class.javaPrimitiveType,
                    android.os.ResultReceiver::class.java,
                )
            } else {
                null
            }
            tetheringStarting = true
            val argStyle = when {
                startTethering4 != null -> "4-arg"
                startTethering3 != null -> "3-arg"
                else -> "2-arg(API16-20)"
            }
            onLog(
                "Starting system SoftAP via startTethering($argStyle): " +
                    "SSID=$targetSsid band=${if (targetBand == 1) "5G" else "2.4G"} ch=$targetChannel",
            )
            val receiver = object : android.os.ResultReceiver(mainHandler) {
                override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                    onLog("startTethering resultCode=$resultCode")
                }
            }
            when {
                startTethering4 != null -> startTethering4.invoke(service, 0, receiver, true, context.packageName)
                startTethering3 != null -> startTethering3.invoke(service, 0, receiver, true)
                else -> startTethering2!!.invoke(service, 0, receiver)
            }
            systemSoftApStarted = true
            pollSystemSoftApReady(wifiManager, targetSsid, targetPsk, targetChannel, allowP2pFallback, attempt = 0)
            true
        } catch (t: Throwable) {
            tetheringStarting = false
            val c = t.cause ?: t
            onLog("startSystemSoftAp unavailable (${c.javaClass.simpleName}: ${c.message})")
            false
        }
    }

    private fun pollSystemSoftApReady(
        wifiManager: WifiManager,
        fallbackSsid: String,
        fallbackPsk: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
        attempt: Int,
    ) {
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
        if (apState == 13) {
            tetheringStarting = false
            ssid = fallbackSsid
            passphrase = fallbackPsk
            channel = preferredChannel
            refreshRunningSoftApConfig(preferredChannel)
            connectType = 2
            transportReady = true
            val ip = getLocalIpv4() ?: "192.168.5.1"
            onLog("System SoftAP ready (attempt=$attempt): SSID=$ssid ch=$channel freq=${channelToFreq(channel)} IP=$ip")
            return
        }
        if (attempt < 10) {
            mainHandler.postDelayed({
                pollSystemSoftApReady(wifiManager, fallbackSsid, fallbackPsk, preferredChannel, allowP2pFallback, attempt + 1)
            }, 400L)
        } else {
            tetheringStarting = false
            onLog("System SoftAP start timeout (apState=$apState)")
            if (!startLocalOnlyHotspot(preferredChannel, allowP2pFallback) && allowP2pFallback && !transportReady) {
                startWifiP2pGroup()
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun startLocalOnlyHotspot(preferredChannel: Int, allowP2pFallback: Boolean): Boolean {
        // LocalOnlyHotspot 整套（WifiManager.startLocalOnlyHotspot / LocalOnlyHotspotCallback /
        // LocalOnlyHotspotReservation）都是 API 26 才有的。安卓 5.1 上连这个内部类都不存在，
        // 走进去只会 NoClassDefFoundError（原来靠外层 catch(Throwable) 兜成 false，但每次都要抛一次）。
        // 这里直接跳过，交给上层退回系统 SoftAP / Wi-Fi P2P。
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            onLog("LocalOnlyHotspot 需要 Android 8.0（本机 API ${android.os.Build.VERSION.SDK_INT}），跳过")
            return false
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        if (localOnlyHotspotReservation != null || localOnlyHotspotStarting) {
            onLog("LocalOnlyHotspot already active/starting -> skip duplicate request")
            return true
        }
        localOnlyHotspotStarting = true
        return try {
            onLog("Existing SoftAP unavailable -> starting LocalOnlyHotspot")
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    localOnlyHotspotStarting = false
                    localOnlyHotspotReservation = reservation
                    var cfgSsid: String? = null
                    var cfgPsk: String? = null
                    var cfgBssid: String? = null
                    var cfgChannel = 0
                    var cfgBand = 0
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        try {
                            val softApCfg = reservation.javaClass.getMethod("getSoftApConfiguration").invoke(reservation)
                            if (softApCfg != null) {
                                cfgSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                                cfgPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                                cfgBssid = softApCfg.javaClass.getMethod("getBssid").invoke(softApCfg)?.toString()
                                cfgChannel = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                                cfgBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    if (cfgSsid.isNullOrEmpty() || cfgPsk.isNullOrEmpty()) {
                        @Suppress("DEPRECATION")
                        val cfg = reservation.wifiConfiguration
                        @Suppress("DEPRECATION")
                        if (cfgSsid.isNullOrEmpty()) cfgSsid = cfg?.SSID
                        @Suppress("DEPRECATION")
                        if (cfgPsk.isNullOrEmpty()) cfgPsk = cfg?.preSharedKey
                    }
                    cfgSsid = cfgSsid?.trim()?.removeSurrounding("\"")
                    cfgPsk = cfgPsk?.trim()?.removeSurrounding("\"")
                    if (!cfgSsid.isNullOrEmpty()) ssid = cfgSsid
                    if (!cfgPsk.isNullOrEmpty()) passphrase = cfgPsk
                    localOnlyHotspotBssid = cfgBssid
                        ?.trim()
                        ?.lowercase()
                        ?.takeIf { it.isNotEmpty() && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00" }
                    channel = when {
                        cfgChannel > 0 -> cfgChannel
                        cfgBand == 2 -> 149
                        preferredChannel in 1..14 -> preferredChannel
                        else -> 6
                    }
                    connectType = 2
                    transportReady = true
                    onLog("LocalOnlyHotspot started: SSID=$ssid psk=${passphrase.take(2)}*** bssid=${localOnlyHotspotBssid ?: "wildcard"} ch=$channel freq=${channelToFreq(channel)}")
                }

                override fun onStopped() {
                    onLog("LocalOnlyHotspot stopped")
                    localOnlyHotspotStarting = false
                    localOnlyHotspotReservation = null
                    localOnlyHotspotBssid = null
                    transportReady = false
                }

                override fun onFailed(reason: Int) {
                    onLog("LocalOnlyHotspot failed reason=$reason")
                    localOnlyHotspotStarting = false
                    localOnlyHotspotReservation = null
                    if (allowP2pFallback && !transportReady) {
                        onLog("LocalOnlyHotspot failed -> falling back to Wi-Fi P2P GO")
                        startWifiP2pGroup()
                    }
                }
            }
            localOnlyHotspotCallback = callback
            wifiManager.startLocalOnlyHotspot(callback, mainHandler)
            true
        } catch (t: Throwable) {
            localOnlyHotspotStarting = false
            onLog("LocalOnlyHotspot unavailable (${t.javaClass.simpleName}: ${t.message})")
            false
        }
    }

    @Synchronized
    fun release() {
        // LocalOnlyHotspotReservation 是 API 26 的类型，安卓 5.1 上没有这个类；
        // 字段一直是 null，但直接引用 close() 会让这条 invoke 带着不存在的类，先按版本挡一层。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                localOnlyHotspotReservation?.close()
            } catch (_: Throwable) {
            }
        }
        localOnlyHotspotReservation = null
        localOnlyHotspotBssid = null
        localOnlyHotspotCallback = null
        localOnlyHotspotStarting = false
        // 本端拉起的系统软 AP（startTethering）：离开时必须关掉，否则车机热点一直留着、后面
        // HiCar / CarPlay 再开热点就撞「已被占用」。
        if (systemSoftApStarted) {
            systemSoftApStarted = false
            stopSystemTethering()
        }
        tetheringStarting = false
        // Wi-Fi P2P 组同样是全局唯一：本端建过的组离开就拆，别留给下一位（下一位 BUSY 时
        // 会去 removeGroup，等于拆别人的组；这里主动拆更干净）。
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr != null && ch != null) {
            try {
                mgr.removeGroup(ch, null)
                onLog("release: removeGroup requested")
            } catch (t: Throwable) {
                onLog("release: removeGroup failed (${t.javaClass.simpleName}: ${t.message})")
            }
        }
        transportReady = false
    }

    /** 关掉本端通过 startTethering 拉起的系统软 AP（API 30+ 本端不走这条路）。 */
    private fun stopSystemTethering() {
        if (android.os.Build.VERSION.SDK_INT >= 30) return
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return
            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return
            val iCmClass = Class.forName("android.net.IConnectivityManager")
            // 同 startTethering：API 22-29 是 stopTethering(int)，API 30+ 才多出 packageName。
            val stopTethering4 = try {
                iCmClass.getDeclaredMethod(
                    "stopTethering",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
            } catch (_: NoSuchMethodException) {
                null
            }
            if (stopTethering4 != null) {
                stopTethering4.invoke(service, 0, context.packageName)
            } else {
                iCmClass.getDeclaredMethod("stopTethering", Int::class.javaPrimitiveType)
                    .invoke(service, 0)
            }
            onLog("release: stopTethering requested")
        } catch (t: Throwable) {
            val c = t.cause ?: t
            onLog("release: stopTethering failed (${c.javaClass.simpleName}: ${c.message})")
        }
    }

    @SuppressLint("MissingPermission")
    fun startWifiP2pGroup(retryCount: Int = 0) {
        // 上层（onResume / ensureStarted / 授权回调）会短时间内连打几次建组请求，重复的 createGroup
        // 只会刷屏并撞 BUSY，这里把 1.5 秒内的重复首轮调用吞掉。
        val now = android.os.SystemClock.elapsedRealtime()
        if (retryCount == 0 && now - lastP2pAttemptAt < 1500L) {
            onLog("Wi-Fi P2P createGroup already in flight -> skip duplicate request")
            return
        }
        lastP2pAttemptAt = now
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null && !wifiManager.isWifiEnabled) {
                try {
                    @Suppress("DEPRECATION")
                    wifiManager.isWifiEnabled = true
                    onLog("Wi-Fi was disabled; requested enable before P2P group creation")
                } catch (t: Throwable) {
                    onLog("enable Wi-Fi before P2P failed: ${t.message}")
                }
            }
            val mgr = p2pManager ?: (context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager)
            if (mgr == null) {
                onLog("WifiP2pManager unavailable")
                return
            }
            p2pManager = mgr
            val ch = p2pChannel ?: mgr.initialize(context.applicationContext, Looper.getMainLooper(), null).also { p2pChannel = it }
            // 安卓 13 起 P2P 归「附近的 WiFi 设备」，没授权时 createGroup 只会回 reason=0，很难看出原因。
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                onLog("WARN NEARBY_WIFI_DEVICES not granted -> Wi-Fi P2P createGroup will fail (reason=0)")
            }
            onLog("Wi-Fi P2P requestGroupInfo (retry=$retryCount)")
            mgr.requestGroupInfo(ch) { existing ->
                if (existing != null && existing.isGroupOwner && !existing.networkName.isNullOrEmpty()) {
                    onLog("Wi-Fi P2P existing group found: ssid=${existing.networkName} owner=true")
                    applyP2pGroup(existing)
                } else {
                    onLog("Wi-Fi P2P no existing owned group (existing=${existing != null}) -> createGroup")
                    val listener = object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            onLog("Wi-Fi P2P createGroup() success, querying group info…")
                            pollGroupInfo(mgr, ch, attempt = 0)
                        }

                        override fun onFailure(reason: Int) {
                            onLog("Wi-Fi P2P createGroup() failed reason=$reason (retry=$retryCount)")
                            mgr.requestGroupInfo(ch) { grp ->
                                onLog("Wi-Fi P2P onFailure group check: grp=${grp != null} owner=${grp?.isGroupOwner} ssid=${grp?.networkName}")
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
                    // 固定 2.4GHz ch6 社交信道（手机 P2P 扫描不扫 5G 的 GO）+ 持久组（避免空组约 10s 被拆）
                    val cfg = if (Build.VERSION.SDK_INT >= 29) runCatching {
                        val suffix = (android.os.Build.MODEL ?: "Car")
                            .replace(Regex("[^A-Za-z0-9_-]"), "")
                            .take(18).ifBlank { "Car" }
                        android.net.wifi.p2p.WifiP2pConfig.Builder()
                            .setNetworkName("DIRECT-Ck-$suffix")
                            .setPassphrase("carhub" + Integer.toHexString((android.os.Build.MODEL ?: "c").hashCode()))
                            .setGroupOperatingFrequency(2437)
                            .enablePersistentMode(true)
                            .build()
                    }.onFailure { onLog("WARN build WifiP2pConfig failed: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull() else null
                    if (cfg != null) {
                        onLog("Wi-Fi P2P createGroup(config): band=2.4G freq=2437 persistent=true")
                        try {
                            mgr.createGroup(ch, cfg, listener)
                        } catch (t: Throwable) {
                            onLog("createGroup(config) threw ${t.javaClass.simpleName} -> fallback plain createGroup")
                            mgr.createGroup(ch, listener)
                        }
                    } else {
                        mgr.createGroup(ch, listener)
                    }
                }
            }
        } catch (t: Throwable) {
            onLog("Wi-Fi P2P init error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollGroupInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
        mgr.requestGroupInfo(ch) { grp ->
            if (grp != null && !grp.networkName.isNullOrEmpty()) {
                onLog("Wi-Fi P2P group info ready on attempt=$attempt ssid=${grp.networkName} owner=${grp.isGroupOwner}")
                applyP2pGroup(grp)
            } else if (attempt < 4) {
                onLog("Wi-Fi P2P group info null on attempt=$attempt -> retry")
                mainHandler.postDelayed({ pollGroupInfo(mgr, ch, attempt + 1) }, 500L)
            } else {
                onLog("Wi-Fi P2P group info timeout after ${attempt + 1} attempts")
            }
        }
    }

    private fun applyP2pGroup(group: WifiP2pGroup) {
        ssid = group.networkName.orEmpty().ifEmpty { ssid }
        passphrase = group.passphrase.orEmpty().ifEmpty { passphrase }
        val freq = if (android.os.Build.VERSION.SDK_INT >= 29) group.frequency else 0
        channel = when {
            freq >= 5000 -> (freq - 5000) / 5
            freq in 2412..2484 -> (freq - 2407) / 5
            // API<29 has no WifiP2pGroup.getFrequency(); P2P GO on Android 5.1 is 2.4GHz.
            else -> fallbackChannel24g
        }
        connectType = 1 // 1 = Wi-Fi P2P
        transportReady = true
        val ownerMac = group.owner?.deviceAddress?.trim()
        p2pOwnerMac = if (!ownerMac.isNullOrEmpty() && ownerMac != "00:00:00:00:00:00") ownerMac else null
        onLog("Wi-Fi P2P GO ready: SSID=$ssid psk=${passphrase.take(2)}*** freq=${channelToFreq(channel)} ownerMac=${p2pOwnerMac ?: "wildcard"} type=1(P2P)")
    }

    fun diagnosticSnapshot(): String = buildString {
        appendLine("transportReady=$transportReady ssid=$ssid passphrase=${if (passphrase.isEmpty()) "-" else passphrase.take(2) + "***"}")
        appendLine("channel=$channel freq=${channelToFreq(channel)} connectType=$connectType degradedTo24g=$degradedTo24g fallback24g=$fallbackChannel24g p2pOwnerMac=${p2pOwnerMac ?: "-"}")
        appendLine("p2pManager=${p2pManager != null} p2pChannel=${p2pChannel != null} localIpv4=${getLocalIpv4() ?: "-"}")
        appendLine("wifiMac=${getWifiMacAddress() ?: "-"}")
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val apState = try {
            wifiManager?.let { WifiManager::class.java.getMethod("getWifiApState").invoke(it) as? Int }
        } catch (t: Throwable) {
            null
        }
        appendLine("wifiEnabled=${wifiManager?.isWifiEnabled} apState=${apState ?: -1} p2pSupported=${context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT)}")
    }

    fun buildBleConnectionJson(carName: String, phoneManufacturer: String = ""): JSONObject {
        if (connectType == 2) {
            refreshRunningSoftApConfig(channel)
        }
        val reportedMac = sanitizeMac(
            if (connectType == 1) {
                p2pOwnerMac ?: "02:00:00:00:00:00"
            } else {
                getWifiMacAddress(preferSoftAp = true) ?: "02:00:00:00:00:00"
            }
        )
        // ICCOA ServerConnectionInfo "type" (verified against UCarHu ShareLinkService):
        // 1001 = Wi-Fi P2P GO, 1002 = SoftAP (all brands including vivo/OPPO/Xiaomi).
        val wireType = resolveWireConnectType(connectType)
        // 频率上报策略：CarWith 4.x 只认 freq != 0 的 ServerConnectionInfo（freq==0 会静默放弃且不重试），
        // OPPO Car+ 会把 freq<=0 当成 5GHz，所以小米/OPPO 一律按安全信道回一个真实频点。
        val vendor = VendorCompatPolicy.detectVendor(phoneManufacturer)
        val reportedFreq = VendorCompatPolicy.resolveReportedFrequencyMhz(
            reportedChannel = channel,
            vendor = vendor,
            preferredChannel = if (channel in 1..14 || channel in VendorCompatPolicy.SAFE_5G_CHANNELS) {
                channel
            } else {
                VendorCompatPolicy.DEFAULT_SAFE_5G_CHANNEL
            },
            phoneBand = if (channel > 14) 1 else 0,
        )
        return JSONObject().apply {
            put("name", carName)
            put("ssid", ssid)
            put("psk", passphrase)
            put("mac", reportedMac)
            put("freq", reportedFreq)
            put("port", 0)
            put("type", wireType)
        }
    }

    fun channelToFreq(ch: Int): Int = when {
        ch == 14 -> 2484
        ch > 14 -> 5000 + ch * 5
        else -> 2407 + ch * 5
    }

    private fun getWifiMacAddress(preferSoftAp: Boolean = true): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            val entries = ArrayList<NetIfaceMac>()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val hw = try { iface.hardwareAddress } catch (_: Throwable) { null }
                val mac = if (hw != null && hw.size == 6) {
                    hw.joinToString(":") { "%02x".format(it) }
                } else {
                    null
                }
                entries += NetIfaceMac(
                    name = iface.name.orEmpty(),
                    isUp = try { iface.isUp } catch (_: Throwable) { false },
                    mac = mac,
                )
            }
            selectInterfaceMac(
                ifaces = entries,
                preferSoftAp = preferSoftAp,
                localOnlyHotspotBssid = localOnlyHotspotBssid,
                localOnlyHotspotActive = localOnlyHotspotReservation != null,
            )
        } catch (_: Throwable) {
            if (preferSoftAp) localOnlyHotspotBssid else null
        }
    }

    fun getLocalIpv4(): String? {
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

    private fun loadOrCreateSoftApPassphrase(): String {
        return try {
            val sp = CarHubPrefs.of(context, "lynkco_carlink_prefs")
            val saved = sp.getString("softap_psk", null)?.trim().orEmpty()
            if (saved.length >= 8) {
                saved
            } else {
                val defaultPsk = DEFAULT_SOFTAP_PSK
                sp.edit().putString("softap_psk", defaultPsk).apply()
                defaultPsk
            }
        } catch (_: Throwable) {
            DEFAULT_SOFTAP_PSK
        }
    }

    private fun generatePassphrase(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..8).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    internal data class NetIfaceMac(
        val name: String,
        val isUp: Boolean,
        val mac: String?,
    )

    companion object {
        const val WIRE_TYPE_P2P = 1001
        const val WIRE_TYPE_SOFTAP = 1002
        const val DEFAULT_SOFTAP_PSK = "Lynk820A"

        fun resolveWireConnectType(connectType: Int): Int =
            if (connectType == 1) WIRE_TYPE_P2P else WIRE_TYPE_SOFTAP

        fun sanitizeMac(mac: String): String =
            mac.replace(Regex("(?i)ffffff(?=[0-9a-f]{2})"), "")

        internal fun isDedicatedSoftApInterface(name: String): Boolean =
            name.equals("ap0", ignoreCase = true) ||
                name.equals("softap0", ignoreCase = true) ||
                name.startsWith("swlan", ignoreCase = true) ||
                name.equals("wlan1", ignoreCase = true) ||
                name.equals("wlan2", ignoreCase = true) ||
                name.startsWith("ap_br_", ignoreCase = true)

        internal fun selectInterfaceMac(
            ifaces: List<NetIfaceMac>,
            preferSoftAp: Boolean,
            localOnlyHotspotBssid: String?,
            localOnlyHotspotActive: Boolean,
        ): String? {
            if (preferSoftAp) {
                val bssid = localOnlyHotspotBssid?.trim()?.lowercase()
                if (!bssid.isNullOrEmpty() && bssid != "00:00:00:00:00:00" && bssid != "02:00:00:00:00:00") {
                    return bssid
                }
            }
            var softApMac: String? = null
            var hasDedicatedSoftApIface = false
            var wlanMac: String? = null
            var p2pMac: String? = null
            for (iface in ifaces) {
                val isDedicatedSoftAp = isDedicatedSoftApInterface(iface.name)
                if (isDedicatedSoftAp && iface.isUp) {
                    hasDedicatedSoftApIface = true
                }
                val formatted = iface.mac?.trim()?.lowercase() ?: continue
                if (formatted.isEmpty() || formatted == "00:00:00:00:00:00" || formatted == "02:00:00:00:00:00") {
                    continue
                }
                when {
                    isDedicatedSoftAp -> if (softApMac == null) softApMac = formatted
                    iface.name.equals("wlan0", ignoreCase = true) -> if (wlanMac == null) wlanMac = formatted
                    iface.name.startsWith("p2p", ignoreCase = true) -> if (p2pMac == null) p2pMac = formatted
                }
            }
            return if (preferSoftAp) {
                if (softApMac != null) {
                    softApMac
                } else if (hasDedicatedSoftApIface || localOnlyHotspotActive) {
                    // Dedicated SoftAP interface (e.g. swlan0) or LocalOnlyHotspot is active,
                    // but its real BSSID is hidden by Android privacy rules. Return null so BLE
                    // reports wildcard 02:00:00:00:00:00 instead of leaking wlan0's STA MAC,
                    // which causes Xiaomi CarWith to drop the SoftAP group and time out after 10s.
                    null
                } else {
                    wlanMac ?: p2pMac
                }
            } else {
                p2pMac ?: wlanMac ?: softApMac
            }
        }

        fun bandLabelForChannel(ch: Int): String = if (ch > 14) "5G" else "2.4G"
    }
}
