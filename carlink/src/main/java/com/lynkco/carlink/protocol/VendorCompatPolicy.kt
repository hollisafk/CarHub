package com.lynkco.carlink.protocol

import com.lynkco.carlink.config.WirelessMode

/**
 * Normalized phone manufacturer / ICCOA ecosystem classification used to apply
 * verified per-vendor transport, RTSP, audio-focus, and SSID adaptations.
 */
enum class PhoneVendor(val displayName: String) {
    XIAOMI("Xiaomi/CarWith"),
    OPPO("OPPO/Car+"),
    VIVO("vivo/Jovi"),
    HUAWEI_HONOR("Huawei/Honor"),
    GENERIC("ICCOA"),
}

/**
 * Full structured view of the ICCOA BLE GATT ClientInfo JSON written by phones to
 * `2abcc850-9935-4f8a-ba84-123456789101`.
 */
data class BleClientInfo(
    val phoneId: String = "",
    val name: String = "",
    val model: String = "",
    val manufacturer: String = "",
    val band: Int = 1, // 0 = 2.4GHz, 1 = 5GHz
    val channel: Int = 0,
    val p2pMac: String = "",
    val expectConnectType: Int = 0, // 1001 = P2P, 1002 = SoftAP, 1003 = BOTH, 0 = unspecified
    val pinCode: String = "",
    val isReconnectZeroPin: Boolean = false,
    val vendor: PhoneVendor = PhoneVendor.GENERIC,
    val requiresDirectIccoaSsidPrefix: Boolean = false,
)

/**
 * Pure-Kotlin per-phone-vendor compatibility matrix ported from MiAuto + official ICCOA ShareLink/UCar SDK:
 * - Xiaomi / Redmi / POCO (CarWith): RFC 4571 TCP-RTP required (`libmicastcore.so` asserts != UDP),
 *   3-segment `screenInfo`, safe UNII-3 5GHz channels (excluding CH 36 / 5180 MHz).
 * - OPPO / OnePlus / realme (Car+): legacy `model.startsWith("OPPO ")` with null `manufactures`
 *   normalization + `DIRECT-ICCOA-` SSID prefix requirement, 4000ms audio-focus-loss ignore window,
 *   safe UNII-3 5GHz channels (avoiding CH 36 P2P failure).
 * - vivo / iQOO (Jovi InCar): UDP-RTP, full ICCOA 2.0/3.0 dual-stream (`0x800` + ch=7236/7246).
 */
object VendorCompatPolicy {

    const val CONNECT_TYPE_P2P = 1001
    const val CONNECT_TYPE_SOFTAP = 1002
    const val CONNECT_TYPE_BOTH = 1003

    /**
     * Ported from MiAuto `IccoaManager.DEFAULT_5G_CHANNELS`:
     * Excludes CH 36..48 (5180..5240 MHz) because many car P2P drivers reject forced 5180 MHz GO
     * (`P2P: The forced channel for GO (5180 MHz) is not supported for P2P uses`) when OPPO/Xiaomi
     * phones advertise channel=36 in BLE ClientInfo.
     */
    val SAFE_5G_CHANNELS: IntArray = intArrayOf(149, 153, 157, 161, 165)

    const val DEFAULT_SAFE_5G_CHANNEL = 149
    const val DEFAULT_SAFE_24G_CHANNEL = 6

    private const val OPPO_CUSTOMIZED_PREFIX = "OPPO "
    const val OPPO_AUDIO_FOCUS_LOSS_IGNORE_MS = 4_000L
    const val DEFAULT_AUDIO_FOCUS_LOSS_IGNORE_MS = 1_500L

    fun detectVendor(
        manufacturer: String = "",
        model: String = "",
        productName: String = "",
    ): PhoneVendor {
        val mfg = manufacturer.trim()
        val mdl = model.trim()
        val prod = productName.trim()
        if (mfg.isEmpty() && mdl.startsWith(OPPO_CUSTOMIZED_PREFIX, ignoreCase = false)) {
            return PhoneVendor.OPPO
        }
        val combined = "$mfg $mdl $prod"
        return when {
            combined.contains("Xiaomi", ignoreCase = true) ||
                combined.contains("Redmi", ignoreCase = true) ||
                combined.contains("POCO", ignoreCase = true) ||
                combined.contains("CarWith", ignoreCase = true) -> PhoneVendor.XIAOMI

            combined.contains("OPPO", ignoreCase = true) ||
                combined.contains("OnePlus", ignoreCase = true) ||
                combined.contains("realme", ignoreCase = true) ||
                combined.contains("ColorOS", ignoreCase = true) -> PhoneVendor.OPPO

            combined.contains("vivo", ignoreCase = true) ||
                combined.contains("iQOO", ignoreCase = true) ||
                combined.contains("Jovi", ignoreCase = true) -> PhoneVendor.VIVO

            combined.contains("HUAWEI", ignoreCase = true) ||
                combined.contains("HONOR", ignoreCase = true) -> PhoneVendor.HUAWEI_HONOR

            else -> PhoneVendor.GENERIC
        }
    }

    /**
     * Parses BLE GATT ClientInfo JSON, normalizing the legacy OPPO quirk from ShareLinkService
     * where `manufactures` is omitted and `model` starts with `"OPPO "`.
     * Pure-Kotlin parser so behavior is identical on Android runtime and JVM unit tests.
     */
    fun parseBleClientInfo(rawJson: String): BleClientInfo {
        val reconnectZero = rawJson.contains("\"pinCodeOrAuthentication\":\"000000\"")
        if (rawJson.isBlank()) return BleClientInfo(isReconnectZeroPin = reconnectZero)
        val phoneId = extractJsonString(rawJson, "id").ifBlank { extractJsonString(rawJson, "phoneId") }.trim()
        val name = extractJsonString(rawJson, "name").trim()
        val model = extractJsonString(rawJson, "model").ifBlank { name }.trim()
        val rawMfg = extractJsonString(rawJson, "manufactures").ifBlank { extractJsonString(rawJson, "manufacturer") }.trim()
        val legacyOppoQuirk = rawMfg.isEmpty() && model.startsWith(OPPO_CUSTOMIZED_PREFIX)
        val normalizedMfg = if (legacyOppoQuirk) "oppo" else rawMfg
        val band = extractJsonInt(rawJson, "band", 1)
        val channel = extractJsonInt(rawJson, "channel", 0)
        val p2pMac = extractJsonString(rawJson, "mac").trim()
        val expectType = extractJsonInt(rawJson, "type", extractJsonInt(rawJson, "expectConnectType", 0))
        val pinCode = extractJsonString(rawJson, "pinCodeOrAuthentication").trim()
        val vendor = detectVendor(normalizedMfg, model, "")
        return BleClientInfo(
            phoneId = phoneId,
            name = name,
            model = model,
            manufacturer = normalizedMfg,
            band = band,
            channel = channel,
            p2pMac = p2pMac,
            expectConnectType = expectType,
            pinCode = pinCode,
            isReconnectZeroPin = reconnectZero || pinCode == "000000",
            vendor = vendor,
            requiresDirectIccoaSsidPrefix = legacyOppoQuirk,
        )
    }

    private fun extractJsonString(json: String, key: String): String {
        val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val raw = pattern.find(json)?.groupValues?.getOrNull(1) ?: return ""
        return unescapeJsonString(raw)
    }

    internal fun unescapeJsonString(raw: String): String {
        if (!raw.contains('\\')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(c)
                        i++
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun extractJsonInt(json: String, key: String, default: Int): Int {
        // vivo Jovi InCar sends `"type":"1002"` as a quoted JSON string whereas Xiaomi/OPPO send `"type":1002`.
        val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"?(-?\\d+)\"?")
        return pattern.find(json)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: default
    }

    /**
     * Xiaomi CarWith's `libmicastcore.so` (`RTPSender::queueTSPackets`) asserts
     * `mRTPMode != TRANSPORT_UDP` and aborts with SIGABRT on UDP-RTP.
     */
    fun useTcpRtp(vendor: PhoneVendor): Boolean = vendor == PhoneVendor.XIAOMI

    /**
     * Official ICCOA SDK `AudioPlayerMgr.ignoreRequestAudioFocusIfNeeded()`:
     * OPPO Car+ requires a 4000ms cooldown after focus loss so rapid focus transitions
     * do not thrash head-unit audio routing.
     */
    fun audioFocusLossIgnoreMs(vendor: PhoneVendor): Long =
        if (vendor == PhoneVendor.OPPO) OPPO_AUDIO_FOCUS_LOSS_IGNORE_MS
        else DEFAULT_AUDIO_FOCUS_LOSS_IGNORE_MS

    /**
     * Secondary RTSP / CastChannelId port per phone ecosystem:
     * - OPPO Car+ (`com.oplus.ocar` `ChannelType.SECRTSP` / `CastChannelId.SECONDARY`): `7237`
     * - vivo Jovi InCar (`vivo_car_screen`): `7246`
     */
    fun defaultSecondaryRtspPort(vendor: PhoneVendor): Int =
        if (vendor == PhoneVendor.OPPO) IccoaProto.Ports.RTSP_SECONDARY_OPPO
        else IccoaProto.Ports.RTSP_SECONDARY_CLUSTER

    /**
     * Only vivo Jovi InCar swaps its CarLauncher (`com.vivo.carlauncher`, id=12) onto the
     * secondary channel (`7246`) while leaving `7236` as a raw phone mirror.
     * OPPO Car+ renders its native Car+ desktop directly on `7236` and reserves `7237` for
     * secondary/cluster display, so Scheme 2 must NEVER detach `7236` on OPPO phones.
     */
    fun usesVivoSecondaryLauncherSwap(vendor: PhoneVendor): Boolean =
        vendor == PhoneVendor.VIVO

    /**
     * Mirrors `ShareLinkService.createWifiConnection(expectConnectType)`:
     * decides whether to serve the phone over P2P (1001) or SoftAP (1002).
     */
    fun negotiateConnectType(
        wirelessMode: WirelessMode,
        expectConnectType: Int,
        currentConnectType: Int,
        dhcpFailoverActive: Boolean = false,
    ): Int = when (wirelessMode) {
        WirelessMode.P2P_ONLY -> CONNECT_TYPE_P2P
        WirelessMode.SOFTAP_ONLY -> CONNECT_TYPE_SOFTAP
        WirelessMode.SOFTAP_AND_P2P -> when {
            dhcpFailoverActive -> CONNECT_TYPE_P2P
            expectConnectType == CONNECT_TYPE_P2P -> CONNECT_TYPE_P2P
            expectConnectType == CONNECT_TYPE_SOFTAP -> CONNECT_TYPE_SOFTAP
            else -> if (currentConnectType == 1) CONNECT_TYPE_P2P else CONNECT_TYPE_SOFTAP
        }
    }

    /**
     * Selects a safe P2P/SoftAP operating channel:
     * - If the user explicitly picked a 2.4GHz channel (1..11), honors it.
     * - If 5GHz is active, prefers the phone's STA channel ONLY when it is inside
     *   [SAFE_5G_CHANNELS] (149/153/157/161/165), explicitly avoiding CH 36 (5180 MHz)
     *   which car P2P drivers routinely refuse.
     */
    fun selectSafeOperatingChannel(
        preferredChannel: Int,
        phoneStaChannel: Int = 0,
        phoneBand: Int = 1,
    ): Int {
        if (phoneBand == 0) {
            return if (preferredChannel in 1..11) preferredChannel else DEFAULT_SAFE_24G_CHANNEL
        }
        if (preferredChannel in 1..11) {
            return preferredChannel
        }
        if (phoneStaChannel in SAFE_5G_CHANNELS) {
            return phoneStaChannel
        }
        if (preferredChannel in SAFE_5G_CHANNELS) {
            return preferredChannel
        }
        return DEFAULT_SAFE_5G_CHANNEL
    }

    /** Converts a Wi-Fi channel number to its center frequency in MHz (`0` if unknown). */
    fun channelToFreqMhz(ch: Int): Int = when {
        ch <= 0 -> 0
        ch == 14 -> 2484
        ch > 14 -> 5000 + ch * 5
        else -> 2407 + ch * 5
    }

    /**
     * Resolves the `"freq"` field reported in BLE `ServerConnectionInfo`.
     *
     * Verified against Xiaomi CarWith 4.0.25 `P2pController.java:460`:
     * `boolean z10 = (!empty(ssid) && !empty(psk) && !empty(mac) && freq != 0); if (!z10) return;`
     * If `freq == 0`, CarWith silently aborts Wi-Fi/P2P connection without retry until the 10s timeout.
     * Therefore, for Xiaomi phones we NEVER report `0`: if the actual operating channel is unknown
     * (e.g. API 28 unrestricted P2P GO fallback), fall back to a valid safe frequency.
     */
    fun resolveReportedFrequencyMhz(
        reportedChannel: Int,
        vendor: PhoneVendor,
        preferredChannel: Int = DEFAULT_SAFE_5G_CHANNEL,
        phoneBand: Int = 1,
    ): Int {
        val exact = channelToFreqMhz(reportedChannel)
        if (exact > 0) return exact
        // Xiaomi CarWith rejects freq=0; OPPO Car+ WifiP2pService maps freq<=0 to groupOwnerBand=2 (5GHz),
        // which breaks 2.4GHz connections if the actual channel is unknown.
        if (vendor != PhoneVendor.XIAOMI && vendor != PhoneVendor.OPPO) return 0
        val fallbackCh = selectSafeOperatingChannel(
            preferredChannel = preferredChannel,
            phoneStaChannel = 0,
            phoneBand = phoneBand,
        )
        return channelToFreqMhz(fallbackCh)
    }

    /**
     * Validates SoftAP / P2P parameters against OPPO/OnePlus Car+ v17.34+ `ShareLinkService.isValidApInfo`:
     * requires UTF-8 SSID length in `9..32` bytes and 5GHz frequency in `5150..5925` MHz,
     * otherwise Car+ immediately aborts with error 7 (`AP_INVALID`).
     * Returns `null` when valid, or a concise diagnostic reason when incompatible.
     */
    fun validateOppoCarPlusApInfo(ssid: String, freqMhz: Int): String? {
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8).size
        val reasons = mutableListOf<String>()
        if (ssidBytes !in 9..32) {
            reasons.add("ssidBytes=$ssidBytes (OPPO Car+ 17.34+ requires 9..32)")
        }
        if (freqMhz !in 5150..5925) {
            reasons.add("freq=${freqMhz}MHz (OPPO Car+ 17.34+ requires 5150..5925MHz 5GHz)")
        }
        return if (reasons.isEmpty()) null else reasons.joinToString(", ")
    }
}
