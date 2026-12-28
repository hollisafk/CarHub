package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.lynkco.carlink.config.WirelessMode
import java.io.File
import java.net.Inet6Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale

/**
 * Exponential reconnect backoff ported from MiAuto `ReconnectBackoff.java`.
 *
 * After an abnormal wireless disconnect, immediately re-advertising at fixed intervals
 * collides with phone-side Wi-Fi P2P / SoftAP teardown. Exponential backoff
 * (`1.2s -> 2.4s -> 4.8s -> 8.0s`) gives both radios a clean recovery window while
 * keeping manual refreshes and non-wireless events instantaneous.
 */
object ReconnectBackoff {
    const val BASE_MS = 1_200L
    const val MAX_MS = 8_000L

    fun isWirelessBringupFailure(reason: String, renderedAnyFrame: Boolean): Boolean {
        val lower = reason.lowercase(Locale.ROOT)
        if (lower.contains("主动断开") || lower.contains("手机端主动断开")) return false
        if (!renderedAnyFrame) return true
        return lower.contains("unreachable") ||
            lower.contains("wifi") ||
            lower.contains("wi-fi") ||
            lower.contains("dhcp") ||
            lower.contains("p2p") ||
            lower.contains("超时") ||
            lower.contains("断开")
    }

    fun streakAfterFailure(streakBefore: Int, wirelessFailure: Boolean): Int {
        if (!wirelessFailure) return 0
        return maxOf(0, streakBefore) + 1
    }

    fun nextDelayMs(wirelessFailure: Boolean, failureStreak: Int): Long {
        if (!wirelessFailure) return BASE_MS
        var delay = BASE_MS
        val steps = maxOf(1, failureStreak)
        for (i in 1 until steps) {
            if (delay >= MAX_MS) break
            delay = minOf(delay * 2, MAX_MS)
        }
        return delay
    }

    fun resetStreak(): Int = 0
}

/**
 * Unified 6-byte head-unit carId / carBrMac identity policy ported from MiAuto `IccoaManager.generateCarId()`.
 *
 * Android 6+ masks `BluetoothAdapter.getAddress()` to `02:00:00:00:00:00` for non-privileged apps,
 * and sharing a hardcoded constant MAC across head units causes phones to confuse distinct cars
 * and reuse broken paired session keys. Placeholder (`00:00:00:00:00:00` / `02:00:00:00:00:00`)
 * and multicast addresses are rejected; a persisted per-device random unicast locally-administered
 * MAC is generated as the clean fallback and shared identically between BLE advertising and
 * `GetUCarConfigResponse.carBrMac`.
 */
object CarIdentityPolicy {
    private const val PREFS_NAME = "lynkco_carlink_keys"
    private const val KEY_CAR_ID = "car_id_mac_b64"
    private val random = SecureRandom()

    fun isPlaceholderOrInvalid(mac: ByteArray?): Boolean {
        if (mac == null || mac.size != 6) return true
        if (mac.all { it == 0.toByte() }) return true
        if (mac[0] == 0x02.toByte() && mac[1] == 0.toByte() && mac[2] == 0.toByte() &&
            mac[3] == 0.toByte() && mac[4] == 0.toByte() && mac[5] == 0.toByte()
        ) return true
        // Reject multicast addresses (LSB of first octet set)
        if ((mac[0].toInt() and 0x01) != 0) return true
        return false
    }

    fun parseMac(macStr: String?): ByteArray? {
        if (macStr.isNullOrBlank()) return null
        val cleaned = macStr.trim().replace('-', ':')
        val parts = cleaned.split(':')
        if (parts.size != 6) return null
        val out = ByteArray(6)
        for (i in 0 until 6) {
            val v = parts[i].toIntOrNull(16) ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return if (isPlaceholderOrInvalid(out)) null else out
    }

    fun generateRandomUnicastMac(rng: SecureRandom = random): ByteArray {
        val raw = ByteArray(6)
        rng.nextBytes(raw)
        // Locally administered (bit 1 = 1), unicast (bit 0 = 0)
        raw[0] = ((raw[0].toInt() and 0xFC) or 0x02).toByte()
        if (isPlaceholderOrInvalid(raw)) {
            raw[5] = 0x01
        }
        return raw
    }

    fun formatMac(mac: ByteArray): String =
        mac.joinToString(":") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }

    @SuppressLint("MissingPermission", "HardwareIds")
    fun resolveCarIdBytes(context: Context): ByteArray {
        val appCtx = context.applicationContext ?: context
        // 1. Real BT address via Settings.Secure (available on platform-signed 820A)
        val secureMac = try {
            Settings.Secure.getString(appCtx.contentResolver, "bluetooth_address")
        } catch (_: Throwable) {
            null
        }
        parseMac(secureMac)?.let { return it }

        // 2. BluetoothAdapter.address (works when BLUETOOTH_PRIVILEGED / platform signed)
        val adapterMac = try {
            // BluetoothManager 是 API 18 才有的类，Android 4.1–4.3 只能走 getDefaultAdapter。
            val bm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            } else {
                null
            }
            bm?.adapter?.address ?: if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) {
                android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.address
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        parseMac(adapterMac)?.let { return it }

        // 3. Cached persisted random unicast carId
        val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedB64 = sp.getString(KEY_CAR_ID, null)
        if (!cachedB64.isNullOrBlank()) {
            try {
                val decoded = Base64.decode(cachedB64, Base64.NO_WRAP)
                if (!isPlaceholderOrInvalid(decoded)) return decoded
            } catch (_: Throwable) {
            }
        }

        // 4. Generate and persist a unique per-device unicast locally-administered 6-byte ID
        val generated = generateRandomUnicastMac()
        sp.edit().putString(KEY_CAR_ID, Base64.encodeToString(generated, Base64.NO_WRAP)).apply()
        return generated
    }
}

/**
 * RFC 4291 Appendix A modified EUI-64 IPv6 link-local (`fe80::/64`) -> BSSID/MAC recovery,
 * ported directly from MiAuto `P2pInterfaceBssid.kt`.
 *
 * When Android masks `NetworkInterface.hardwareAddress` / `WifiP2pDevice.deviceAddress`,
 * P2P and SoftAP interfaces frequently retain a MAC-derived IPv6 link-local address containing
 * the `ff:fe` EUI-64 marker. Opaque / RFC 7217 privacy identifiers are rejected safely.
 */
object P2pInterfaceBssid {
    fun read(interfaceName: String?): String? {
        if (interfaceName.isNullOrBlank()) return null
        return try {
            val network = NetworkInterface.getByName(interfaceName) ?: return null
            if (!network.isUp || network.isLoopback) return null
            val addresses = network.inetAddresses.toList()
                .filterIsInstance<Inet6Address>()
                .map { it.address }
            fromAddresses(addresses)
        } catch (_: Throwable) {
            null
        }
    }

    fun describe(interfaceName: String?): String {
        if (interfaceName.isNullOrBlank()) return "group interface unnamed"
        return try {
            val network = NetworkInterface.getByName(interfaceName)
                ?: return "interface $interfaceName is gone"
            val linkLocal = network.inetAddresses.toList()
                .filterIsInstance<Inet6Address>()
                .filter { it.isLinkLocalAddress }
                .map { it.address }
            describeLinkLocal(interfaceName, linkLocal)
        } catch (t: Throwable) {
            "interface $interfaceName unreadable (${t.message})"
        }
    }

    fun describeLinkLocal(interfaceName: String, linkLocal: List<ByteArray>): String = when {
        linkLocal.isEmpty() -> "$interfaceName has no IPv6 link-local address"
        linkLocal.mapNotNull(::decode).distinct().size > 1 ->
            "$interfaceName has conflicting MAC-derived IPv6 link-local addresses"
        else -> "$interfaceName has only opaque IPv6 link-local identifiers (no EUI-64 ff:fe)"
    }

    fun fromAddresses(addresses: List<ByteArray>): String? =
        addresses.mapNotNull(::decode).distinct().singleOrNull()

    fun decode(address: ByteArray): String? {
        if (address.size != 16) return null
        val bytes = address.map { it.toInt() and 0xFF }
        if (bytes[0] != 0xFE || bytes[1] != 0x80 || (2..7).any { bytes[it] != 0 }) return null
        if (bytes[11] != 0xFF || bytes[12] != 0xFE) return null
        val mac = listOf(bytes[8] xor 0x02, bytes[9], bytes[10], bytes[13], bytes[14], bytes[15])
        if ((mac[0] and 1) != 0 || mac.all { it == 0 }) return null
        if (mac == listOf(2, 0, 0, 0, 0, 0)) return null
        return mac.joinToString(":") { String.format(Locale.ROOT, "%02x", it) }
    }
}

/**
 * Leak-free interface MAC reader via sysfs (`/sys/class/net/<iface>/address`) and
 * `ip link show <iface>` fallback, ported from MiAuto `InterfaceMacReader.kt`.
 */
object InterfaceMacReader {
    private val PLACEHOLDERS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")
    private val IP_LINK_ETHER = Regex("link/ether (([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2})")

    fun read(iface: String?): String? {
        if (iface.isNullOrBlank()) return null
        return fromSysfs(iface) ?: fromIpLink(iface)
    }

    fun fromSysfs(iface: String): String? = try {
        val file = File("/sys/class/net/$iface/address")
        if (file.exists()) usableOrNull(file.readText()) else null
    } catch (_: Throwable) {
        null
    }

    fun fromIpLink(iface: String): String? {
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec(arrayOf("ip", "link", "show", iface))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val match = IP_LINK_ETHER.find(output)
            usableOrNull(match?.groupValues?.get(1))
        } catch (_: Throwable) {
            null
        } finally {
            try { process?.errorStream?.close() } catch (_: Throwable) {}
            try { process?.outputStream?.close() } catch (_: Throwable) {}
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }

    internal fun usableOrNull(mac: String?): String? {
        val trimmed = mac?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (trimmed.isEmpty() || trimmed in PLACEHOLDERS) null else trimmed
    }
}

/**
 * Multi-source BSSID resolution policy ported from MiAuto `SoftApBssidPolicy.kt`.
 * Strictly validates MAC shape and rejects `00:00:00:00:00:00` / `02:00:00:00:00:00`,
 * while preserving genuine randomized locally-administered AP MACs (`02:xx:...`).
 */
object SoftApBssidPolicy {
    private val PLACEHOLDERS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")
    private val MAC_SHAPE = Regex("^[0-9a-fA-F]{2}([:-][0-9a-fA-F]{2}){5}$")

    fun choose(
        staticOverride: String? = null,
        shellMac: String? = null,
        hardwareAddress: String? = null,
        ipv6DerivedMac: String? = null,
    ): String? = listOf(staticOverride, shellMac, hardwareAddress, ipv6DerivedMac)
        .firstOrNull { isUsable(it) }
        ?.let { normalise(it) }

    fun isUsable(mac: String?): Boolean {
        val trimmed = mac?.trim().orEmpty()
        if (!MAC_SHAPE.matches(trimmed)) return false
        return normalise(trimmed) !in PLACEHOLDERS
    }

    private fun normalise(mac: String): String =
        mac.trim().replace('-', ':').lowercase(Locale.ROOT)
}

/**
 * Candidate network interface description for AP identification (ported from MiAuto `SoftApNetworkPolicy.kt`).
 */
data class ApInterfaceCandidate(
    val name: String,
    val isLoopback: Boolean,
    val isUp: Boolean,
    val siteLocalIpv4: String?,
)

object SoftApNetworkPolicy {
    private val PREFERRED_PREFIXES = listOf("ap", "swlan", "softap", "wlan")
    private val EXCLUDED_PREFIXES = listOf(
        "p2p-", "tun", "dummy", "apcli", "sta", "seth_lte",
        "eth", "rndis", "rmnet", "ccmni", "usb", "veth", "bridge", "br",
    )

    fun pickApInterface(
        candidates: List<ApInterfaceCandidate>,
        stationIpv4: String? = null,
    ): ApInterfaceCandidate? = eligible(candidates, stationIpv4).minByOrNull { rank(it.name) }

    fun eligible(
        candidates: List<ApInterfaceCandidate>,
        stationIpv4: String? = null,
    ): List<ApInterfaceCandidate> = candidates.filter { isEligible(it, stationIpv4) }

    private fun isEligible(candidate: ApInterfaceCandidate, stationIpv4: String?): Boolean =
        candidate.isUp && !candidate.isLoopback && candidate.siteLocalIpv4 != null &&
            !isExcluded(candidate.name) &&
            !(stationIpv4 != null && candidate.siteLocalIpv4 == stationIpv4)

    private fun isExcluded(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return EXCLUDED_PREFIXES.any { lower.startsWith(it) }
    }

    private fun rank(name: String): Int {
        val lower = name.lowercase(Locale.ROOT)
        val idx = PREFERRED_PREFIXES.indexOfFirst { lower.startsWith(it) }
        return if (idx >= 0) idx else PREFERRED_PREFIXES.size
    }
}

/**
 * 2.4 GHz channel safety check ported from MiAuto `P2pChannelPolicy.kt`.
 * Channels 12/13 (2467/2472 MHz) are invisible to FCC-domain phones.
 */
object P2pChannelPolicy {
    private const val CHANNEL_1_MHZ = 2412
    private const val MAX_CLIENT_SAFE_2GHZ_MHZ = 2462
    private const val CHANNEL_13_MHZ = 2472
    const val CHANNEL_14_MHZ = 2484

    fun is24GHz(frequencyMhz: Int): Boolean = frequencyMhz in CHANNEL_1_MHZ..CHANNEL_14_MHZ

    fun channelFor(frequencyMhz: Int): Int = when {
        frequencyMhz == CHANNEL_14_MHZ -> 14
        frequencyMhz < CHANNEL_1_MHZ || frequencyMhz > CHANNEL_13_MHZ -> 0
        (frequencyMhz - CHANNEL_1_MHZ) % 5 != 0 -> 0
        else -> (frequencyMhz - CHANNEL_1_MHZ) / 5 + 1
    }

    fun isClientUnfriendly(frequencyMhz: Int): Boolean =
        is24GHz(frequencyMhz) && frequencyMhz > MAX_CLIENT_SAFE_2GHZ_MHZ

    fun describe(frequencyMhz: Int): String {
        val ch = channelFor(frequencyMhz)
        return if (ch == 0) "unknown channel" else "channel $ch"
    }
}

/**
 * Bounded wait policy for active P2P group IPv4 + interface BSSID resolution
 * (ported from MiAuto `P2pCredentialWaitPolicy.kt`).
 */
object P2pCredentialWaitPolicy {
    const val INTERFACE_GRACE_MILLIS = 3_000L

    fun ready(
        ipReady: Boolean,
        owner: Boolean,
        fromCurrentInterface: Boolean,
        maskedBssid: Boolean,
        elapsedMillis: Long,
    ): Boolean {
        if (!ipReady) return false
        if (!owner) return true
        if (maskedBssid) return elapsedMillis >= INTERFACE_GRACE_MILLIS
        return fromCurrentInterface || elapsedMillis >= INTERFACE_GRACE_MILLIS
    }
}

/**
 * Tracks consecutive authenticated sessions that ended with 0 rendered video frames
 * (ported from MiAuto `VideoStarvationPolicy.kt`).
 */
object VideoStarvationPolicy {
    const val ADVISE_AFTER_STARVED_SESSIONS = 3

    fun shouldAdvise(consecutiveStarvedSessions: Int): Boolean =
        consecutiveStarvedSessions == ADVISE_AFTER_STARVED_SESSIONS

    fun nextStreak(current: Int, reachedHandshake: Boolean, renderedAnyFrame: Boolean): Int = when {
        !reachedHandshake -> current
        renderedAnyFrame -> 0
        else -> current + 1
    }
}

/**
 * Canvas size negotiation policy ported from MiAuto `ScreenSizePolicy.java`.
 */
object ScreenSizePolicy {
    fun needsRenegotiation(nowW: Int, nowH: Int, initW: Int, initH: Int): Boolean {
        if (nowW <= 0 || nowH <= 0) return false
        if (initW <= 0 || initH <= 0) return true
        return nowW != initW || nowH != initH
    }
}

/**
 * Android 9 (API 28) / Lynk&Co 820A SoftAP state-machine guard and self-healing policy.
 *
 * Root cause prevented: calling `IConnectivityManager.startTethering(0)` while `SoftApManager`
 * is already in `WIFI_AP_STATE_ENABLING (12)` causes Android 9 `WifiStateMachinePrime` to fire
 * `CMD_AP_STOPPED` and poison `mWifiApState = 14 (WIFI_AP_STATE_FAILED)` with an orphaned
 * `SoftApManager`, blocking even manual Settings toggles until Wi-Fi STA is toggled ON -> OFF.
 */
object SoftApStatePolicy {
    const val AP_STATE_DISABLING = 10
    const val AP_STATE_DISABLED = 11
    const val AP_STATE_ENABLING = 12
    const val AP_STATE_ENABLED = 13
    const val AP_STATE_FAILED = 14
    const val FAILED_RECOVERY_COOLDOWN_MS = 30_000L

    enum class Action {
        REUSE_RUNNING,
        WAIT_ENABLING,
        WAIT_DISABLING,
        START_FRESH,
        RECOVER_FROM_FAILED,
    }

    fun decideAction(apState: Int): Action = when (apState) {
        AP_STATE_ENABLED -> Action.REUSE_RUNNING
        AP_STATE_ENABLING -> Action.WAIT_ENABLING
        AP_STATE_DISABLING -> Action.WAIT_DISABLING
        AP_STATE_FAILED -> Action.RECOVER_FROM_FAILED
        else -> Action.START_FRESH
    }

    fun isCachedSystemSoftApValid(apState: Int, softApIpv4: String?): Boolean {
        if (apState == -1) return true
        if (apState != AP_STATE_ENABLED) return false
        return softApIpv4 == null || isPlausibleSoftApIpv4(softApIpv4)
    }

    fun isPlausibleSoftApIpv4(ip: String?): Boolean {
        val trimmed = ip?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        // Reject Lynk&Co internal bridge br0 (198.18.x.x) and IPv4 link-local (169.254.x.x)
        if (trimmed.startsWith("198.18.") || trimmed.startsWith("169.254.")) return false
        return trimmed.startsWith("192.168.") || trimmed.startsWith("10.") || trimmed.startsWith("172.")
    }

    fun canAttemptFailedRecovery(lastRecoveryElapsedMs: Long, nowElapsedMs: Long): Boolean {
        if (lastRecoveryElapsedMs <= 0L) return true
        return (nowElapsedMs - lastRecoveryElapsedMs) >= FAILED_RECOVERY_COOLDOWN_MS
    }
}

/**
 * Policy for handling SoftAP BLE-to-TCP stalls on Lynk&Co 820A (`wlan0` / `192.168.5.1/28`).
 *
 * Root cause observed on Xiaomi 17 Pro (HyperOS 4): CarWith connects to the car's SoftAP via
 * `WifiP2pManager.connect()` (`p2p-wlan0-0`), associates at L2, and even passes IPv6 NS, yet
 * IPv4 DHCP can silently stall (~8.6–8.8s timeout -> disassociate) WITHOUT `dnsmasq` ever
 * logging `"no address available"`. When that happens in [WirelessMode.SOFTAP_AND_P2P], we
 * automatically fail over to a real Wi-Fi Direct P2P GO (`192.168.49.1/24`, `type=1001`).
 */
object SoftApDhcpFailoverPolicy {
    const val DNSMASQ_CHECK_DELAY_MS = 5_000L
    const val STALL_CHECK_DELAY_MS = 11_000L

    enum class StallAction {
        NONE,
        SWITCH_TO_P2P,
        ADVISE_SWITCH_MODE,
    }

    fun decideOnStall(
        wirelessMode: WirelessMode,
        vendor: PhoneVendor,
        consecutiveSoftApStalls: Int,
    ): StallAction {
        if (consecutiveSoftApStalls <= 0) return StallAction.NONE
        val threshold = if (vendor == PhoneVendor.XIAOMI) 1 else 2
        if (consecutiveSoftApStalls < threshold) return StallAction.NONE
        return when (wirelessMode) {
            WirelessMode.SOFTAP_AND_P2P -> StallAction.SWITCH_TO_P2P
            WirelessMode.SOFTAP_ONLY -> StallAction.ADVISE_SWITCH_MODE
            WirelessMode.P2P_ONLY -> StallAction.NONE
        }
    }
}

/**
 * Lynk&Co 820A (Broadcom/LGE `vendor.lge.hostapd.txopcheck`) SoftAP RF health detector.
 *
 * Root cause observed on 820A after app update / boot `startTethering(0)`:
 * `SoftApManager` reports `StartedState` (`apState=13`, `wlan0=192.168.5.1/28`), yet `hostapd`
 * enters a zombie RF state logging `chnaim stats : chanspec=0xd095 txop=0 bgnoise=0` (or `txop=1`)
 * every ~300ms with 0 stations able to associate until SoftAP is cycled OFF -> ON (after which
 * `hostapd` logs `txop=99..100 bgnoise=-80..-92` every 2s and phones connect in <1s).
 */
object HostapdRfHealthPolicy {
    const val POST_START_CHECK_DELAY_MS = 3_500L
    const val CYCLE_COOLDOWN_MS = 20_000L
    const val MAX_AUTO_CYCLES = 2
    const val DEAD_RF_MAX_TXOP = 5
    const val MIN_CONSECUTIVE_DEAD_SAMPLES = 2

    private val CHNAIM_REGEX = Regex(
        """chnaim stats\s*:\s*chanspec=\S+\s+txop=(-?\d+)\s+bgnoise=(-?\d+)""",
        RegexOption.IGNORE_CASE,
    )
    // Matches `logcat -v epoch` prefix: "1798245372.978 15288 15288 W hostapd :"
    private val EPOCH_PREFIX_REGEX = Regex("""^\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+[VDIWEFA]\b""")
    // Matches standard `threadtime` prefix: "12-26 08:36:12.978 15288 15288 W hostapd :"
    private val THREADTIME_PID_REGEX = Regex("""^\s*\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+(\d+)\s+\d+\s+[VDIWEFA]\b""")

    enum class RfHealth {
        HEALTHY,
        DEAD_RF,
        UNKNOWN,
    }

    data class ChnaimSample(
        val txop: Int,
        val bgnoise: Int,
        val epochSec: Double = 0.0,
        val pid: Int = 0,
    ) {
        val isDeadRf: Boolean get() = bgnoise == 0 && txop in 0..DEAD_RF_MAX_TXOP
        val isHealthy: Boolean get() = bgnoise < 0 || txop >= 10
    }

    data class HealthSnapshot(
        val health: RfHealth,
        val latestPid: Int = 0,
    )

    fun parseSamples(logcatText: String): List<ChnaimSample> {
        if (logcatText.isBlank()) return emptyList()
        val out = ArrayList<ChnaimSample>()
        for (line in logcatText.lineSequence()) {
            val m = CHNAIM_REGEX.find(line) ?: continue
            val txop = m.groupValues[1].toIntOrNull() ?: continue
            val bgnoise = m.groupValues[2].toIntOrNull() ?: continue
            var epochSec = 0.0
            var pid = 0
            val em = EPOCH_PREFIX_REGEX.find(line)
            if (em != null) {
                epochSec = em.groupValues[1].toDoubleOrNull() ?: 0.0
                pid = em.groupValues[2].toIntOrNull() ?: 0
            } else {
                val tm = THREADTIME_PID_REGEX.find(line)
                if (tm != null) {
                    pid = tm.groupValues[1].toIntOrNull() ?: 0
                }
            }
            out.add(ChnaimSample(txop = txop, bgnoise = bgnoise, epochSec = epochSec, pid = pid))
        }
        return out
    }

    /**
     * Evaluates `hostapd` `chnaim stats` logcat lines while filtering out stale samples from
     * previous `hostapd` instances (`epochSec < minEpochSec` or `pid == excludePid`).
     */
    fun evaluateLogcatSnapshot(
        logcatText: String,
        minEpochSec: Double = 0.0,
        excludePid: Int = 0,
    ): HealthSnapshot {
        val samples = parseSamples(logcatText).filter { sample ->
            val afterMinEpoch = minEpochSec <= 0.0 || sample.epochSec <= 0.0 || sample.epochSec >= minEpochSec
            val notExcludedPid = excludePid <= 0 || sample.pid <= 0 || sample.pid != excludePid
            afterMinEpoch && notExcludedPid
        }
        if (samples.size < MIN_CONSECUTIVE_DEAD_SAMPLES) {
            return HealthSnapshot(RfHealth.UNKNOWN, latestPid = samples.lastOrNull()?.pid ?: 0)
        }
        val latest = samples.last()
        if (latest.isHealthy) {
            return HealthSnapshot(RfHealth.HEALTHY, latestPid = latest.pid)
        }
        val tail = samples.takeLast(MIN_CONSECUTIVE_DEAD_SAMPLES)
        if (tail.all { it.isDeadRf }) {
            return HealthSnapshot(RfHealth.DEAD_RF, latestPid = latest.pid)
        }
        return HealthSnapshot(RfHealth.UNKNOWN, latestPid = latest.pid)
    }

    fun evaluateLogcat(
        logcatText: String,
        minEpochSec: Double = 0.0,
        excludePid: Int = 0,
    ): RfHealth = evaluateLogcatSnapshot(logcatText, minEpochSec, excludePid).health

    fun canAttemptDeadRfCycle(
        lastCycleElapsedMs: Long,
        nowElapsedMs: Long,
        consecutiveCycles: Int,
    ): Boolean {
        if (consecutiveCycles >= MAX_AUTO_CYCLES) return false
        if (lastCycleElapsedMs <= 0L) return true
        return (nowElapsedMs - lastCycleElapsedMs) >= CYCLE_COOLDOWN_MS
    }
}

/**
 * Policy for handling 820A SoftAP 13-IP DHCP pool exhaustion (`dnsmasq: no address available`).
 *
 * Verified on 820A Android 9 (`netd` launches `dnsmasq` without `--dhcp-leasefile`):
 * all 13 leases (`192.168.5.2..14`) live purely in `dnsmasq` process memory. Cycling SoftAP
 * (`stopTethering(0)` -> wait DISABLED -> `startTethering(0)`) sends `SIGTERM` to `dnsmasq`,
 * immediately freeing all 13 IPs while keeping the phone on fast 5GHz CH149 SoftAP.
 */
object SoftApDhcpResetPolicy {
    const val RESET_COOLDOWN_MS = 20_000L
    const val MAX_AUTO_RESETS_BEFORE_P2P = 1

    enum class ExhaustionAction {
        RESET_SOFTAP_DHCP,
        SWITCH_TO_P2P,
        ADVISE_MANUAL_RESET,
    }

    fun decideOnExhaustion(
        autoResetEnabled: Boolean,
        wirelessMode: WirelessMode,
        consecutiveResets: Int,
        lastResetElapsedMs: Long,
        nowElapsedMs: Long,
    ): ExhaustionAction {
        val cooldownReady = lastResetElapsedMs <= 0L || (nowElapsedMs - lastResetElapsedMs) >= RESET_COOLDOWN_MS
        if (autoResetEnabled && consecutiveResets < MAX_AUTO_RESETS_BEFORE_P2P && cooldownReady) {
            return ExhaustionAction.RESET_SOFTAP_DHCP
        }
        return if (wirelessMode == WirelessMode.SOFTAP_AND_P2P) {
            ExhaustionAction.SWITCH_TO_P2P
        } else {
            ExhaustionAction.ADVISE_MANUAL_RESET
        }
    }
}
