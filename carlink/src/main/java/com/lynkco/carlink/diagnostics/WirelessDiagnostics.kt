package com.lynkco.carlink.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.lynkco.carlink.config.CarLinkPrefs
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/**
 * Wireless-only environment diagnostics for the legacy Android 5.1 build.
 *
 * This intentionally does not inspect USB/AOA: the legacy branch only supports
 * BLE discovery plus Wi-Fi/P2P transport.
 */
object WirelessDiagnostics {

    fun collect(context: Context, prefs: CarLinkPrefs? = null): String = buildString {
        appendLine("===== 无线环境诊断 =====")
        appendLine("时间=${System.currentTimeMillis()}")
        appendLine("设备=${Build.MANUFACTURER}/${Build.MODEL}")
        appendLine("系统=Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("ABI=${primaryAbi()}")
        appendLine()

        appendLine("【应用配置】")
        if (prefs != null) {
            appendLine("车机名=${prefs.carName}")
            appendLine("连接模式=${prefs.wirelessMode.name} (${prefs.wirelessMode.label})")
            appendLine("首选信道=${prefs.wifi24gChannel}")
            appendLine("帧率=${prefs.fps} FPS")
            appendLine("协议兼容1.5=${prefs.protocolCompat10}")
        } else {
            appendLine("未提供偏好配置")
        }
        appendLine()

        appendLine("【权限】")
        appendPermission(context, Manifest.permission.ACCESS_FINE_LOCATION, "精确定位/BLE 扫描")
        appendPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION, "粗略定位/BLE 扫描")
        appendPermission(context, Manifest.permission.RECORD_AUDIO, "麦克风/语音")
        appendLine()

        appendLine("【BLE】")
        val pm = context.packageManager
        appendLine("BLE 特性=${yesNo(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))}")
        appendLine("蓝牙主机特性=${yesNo(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH))}")
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager
        val adapter = bluetoothManager?.adapter
        if (adapter == null) {
            appendLine("BluetoothAdapter=不可用")
        } else {
            appendLine("蓝牙开启=${yesNo(runCatching { adapter.isEnabled }.getOrDefault(false))}")
            appendLine("蓝牙状态=${adapterStateName(runCatching { adapter.state }.getOrDefault(-1))}")
            appendLine("BLE 广播能力=${yesNo(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))}")
        }
        appendLine()

        appendLine("【Wi-Fi / P2P】")
        appendLine("Wi-Fi 特性=${yesNo(pm.hasSystemFeature(PackageManager.FEATURE_WIFI))}")
        appendLine("Wi-Fi Direct 特性=${yesNo(pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT))}")
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            appendLine("WifiManager=不可用")
        } else {
            appendLine("Wi-Fi 开启=${yesNo(runCatching { wifi.isWifiEnabled }.getOrDefault(false))}")
            runCatching {
                val info = wifi.connectionInfo
                if (info == null) {
                    appendLine("当前连接=无")
                } else {
                    val ssid = info.ssid?.trim('"').orEmpty()
                    appendLine("当前 SSID=${if (ssid.isEmpty() || ssid == "<unknown ssid>") "<未获取>" else ssid}")
                    appendLine("链路速率=${info.linkSpeed} Mbps")
                    appendLine("频率=${info.frequency} MHz")
                    appendLine("Wi-Fi IP=${formatIp(info.ipAddress)}")
                }
            }.onFailure { appendLine("Wi-Fi 连接信息读取失败=${it.javaClass.simpleName}") }
        }
        appendLine("IPv4 地址=${ipv4Addresses().ifEmpty { "无" }}")
        appendLine()

        appendLine("【视频解码】")
        appendH264Decoders()
    }

    private fun StringBuilder.appendPermission(context: Context, permission: String, label: String) {
        val granted = ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
        appendLine("$label=${if (granted) "已授权" else "未授权"}")
    }

    private fun primaryAbi(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS?.firstOrNull() ?: Build.CPU_ABI ?: "未知"
        } else {
            @Suppress("DEPRECATION")
            Build.CPU_ABI ?: "未知"
        }
    }

    private fun adapterStateName(state: Int): String = when (state) {
        android.bluetooth.BluetoothAdapter.STATE_OFF -> "OFF"
        android.bluetooth.BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
        android.bluetooth.BluetoothAdapter.STATE_ON -> "ON"
        android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
        else -> "UNKNOWN($state)"
    }

    private fun formatIp(ip: Int): String {
        if (ip == 0) return "0.0.0.0"
        return String.format(
            Locale.US,
            "%d.%d.%d.%d",
            ip and 0xFF,
            (ip shr 8) and 0xFF,
            (ip shr 16) and 0xFF,
            (ip shr 24) and 0xFF,
        )
    }

    private fun ipv4Addresses(): String {
        val result = ArrayList<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        result += "${iface.name}:${address.hostAddress}"
                    }
                }
            }
        }
        return result.joinToString(", ")
    }

    private fun StringBuilder.appendH264Decoders() {
        try {
            @Suppress("DEPRECATION")
            val codecCount = MediaCodecList.getCodecCount()
            val names = ArrayList<String>()
            for (i in 0 until codecCount) {
                val info = MediaCodecList.getCodecInfoAt(i)
                if (info.isEncoder) continue
                val supportsAvc = info.supportedTypes.any {
                    it.equals("video/avc", ignoreCase = true)
                }
                if (supportsAvc) names += info.name
            }
            if (names.isEmpty()) {
                appendLine("H.264 解码器=系统未报告")
            } else {
                appendLine("H.264 解码器数量=${names.size}")
                names.take(8).forEach { appendLine("- $it") }
                if (names.size > 8) appendLine("- …其余 ${names.size - 8} 个省略")
            }
        } catch (t: Throwable) {
            appendLine("H.264 解码器读取失败=${t.javaClass.simpleName}:${t.message}")
        }
    }

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"
}
