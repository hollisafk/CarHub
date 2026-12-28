package io.github.gcbond.openhc.common

import java.util.Locale

/**
 * RFC 4291 Appendix A modified EUI-64 IPv6 链路本地地址（`fe80::/64`）到 MAC/BSSID 的还原，
 * 供 CarLink 与 CarPlay 两侧共用（原 MiAuto `P2pInterfaceBssid.kt` 的公共实现）。
 *
 * 安卓会掩盖 `NetworkInterface.hardwareAddress` / `WifiP2pDevice.deviceAddress` 时，
 * P2P 与 SoftAP 接口往往还留着带 `ff:fe` EUI-64 标记的 MAC 派生链路本地地址；
 * RFC 7217 隐私地址等不透明标识符会被安全拒绝。
 */
object LinkLocalMac {

    /** 从 16 字节 IPv6 地址还原 MAC；不是 EUI-64 链路本地地址或结果无效时返回 null。 */
    fun decode(address: ByteArray, upperCase: Boolean = true): String? {
        if (address.size != 16) return null
        val bytes = address.map { it.toInt() and 0xff }
        if (bytes[0] != 0xfe || bytes[1] != 0x80 || (2..7).any { bytes[it] != 0 }) return null
        if (bytes[11] != 0xff || bytes[12] != 0xfe) return null
        val mac = listOf(bytes[8] xor 0x02, bytes[9], bytes[10], bytes[13], bytes[14], bytes[15])
        if ((mac[0] and 1) != 0 || mac.all { it == 0 }) return null
        if (mac == listOf(2, 0, 0, 0, 0, 0)) return null
        val format = if (upperCase) "%02X" else "%02x"
        return mac.joinToString(":") { String.format(Locale.ROOT, format, it) }
    }

    /** 从一组地址里取唯一一个 MAC；无解或冲突时返回 null。 */
    fun fromAddresses(addresses: List<ByteArray>, upperCase: Boolean = true): String? =
        addresses.mapNotNull { decode(it, upperCase) }.distinct().singleOrNull()

    /**
     * 诊断描述。[opaqueSuffix] 用于两端略有差异的结尾文案；[upperCase] 控制 MAC 十六进制大小写。
     */
    fun describeLinkLocal(
        interfaceName: String,
        linkLocal: List<ByteArray>,
        opaqueSuffix: String = ", so its MAC cannot be derived",
        upperCase: Boolean = true,
    ): String = when {
        linkLocal.isEmpty() -> "$interfaceName has no IPv6 link-local address"
        linkLocal.mapNotNull { decode(it, upperCase) }.distinct().size > 1 ->
            "$interfaceName has conflicting MAC-derived IPv6 link-local addresses"
        else -> "$interfaceName has only opaque IPv6 link-local identifiers (no EUI-64 ff:fe)$opaqueSuffix"
    }
}
