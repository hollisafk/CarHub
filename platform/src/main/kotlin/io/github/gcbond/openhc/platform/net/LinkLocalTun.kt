package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.platform.compat.DiagLog
import java.io.File

/**
 * CarPlay 有线 NCM 桥的 fe80::/64 TUN 辅助：环境探测、以及尽力而为的路由/组播修复。
 * 建 TUN 本身在 [WiredVpnService.establishLinkLocalTun] 中完成，这里只做系统层检查与修补。
 */
internal object LinkLocalTun {
    private const val TAG = WiredVpnService.TAG

    const val DEFAULT_LINK_LOCAL = "fe80::2"
    const val MTU = 1500

    fun tunDevicePresent(): Boolean = File("/dev/tun").exists() || File("/dev/net/tun").exists()

    fun probeEnvironment(): String {
        val legacy = File("/dev/tun")
        val modern = File("/dev/net/tun")
        val node = when {
            legacy.exists() -> "/dev/tun present"
            modern.exists() -> "/dev/net/tun present"
            else -> "no /dev/tun and no /dev/net/tun (kernel CONFIG_TUN missing?)"
        }
        val ipv6 = try {
            val channel = java.nio.channels.DatagramChannel.open()
            val opened = channel.isOpen
            runCatching { channel.close() }
            if (opened) "AF_INET6 socket ok" else "AF_INET6 channel not open"
        } catch (error: Throwable) {
            "AF_INET6 socket unavailable: ${error.message}"
        }
        return "$node; $ipv6"
    }

    fun ensureFe80Route() {
        try {
            val dev = findTunInterface()
            if (dev == null) {
                DiagLog.w(TAG, "wired vpn route check: no tun interface found")
                return
            }
            if (hasFe80Route(dev)) {
                DiagLog.i(TAG, "wired vpn fe80 route present on $dev")
                return
            }
            val add = "ip -6 route add fe80::/64 dev $dev"
            var repaired = false
            for (shell in arrayOf(arrayOf("su", "-c", add), arrayOf("/system/xbin/su", "-c", add))) {
                try {
                    val exit = execWithTimeout(shell, 4_000)
                    if (hasFe80Route(dev)) {
                        DiagLog.i(TAG, "wired vpn fe80 route repaired via ${shell[0]} exit=$exit")
                        repaired = true
                        break
                    }
                } catch (error: Throwable) {
                    DiagLog.w(TAG, "wired vpn route repair attempt failed: ${error.message}")
                }
            }
            if (!repaired) {
                DiagLog.w(TAG, "wired vpn fe80 route still missing on $dev; AirPlay connect will stall")
            }
        } catch (error: Throwable) {
            DiagLog.w(TAG, "wired vpn route check failed: ${error.message}")
        }
    }

    fun ensureTunMulticast() {
        try {
            val dev = findTunInterface()
            if (dev == null) return
            if (hasMulticastFlag(dev)) {
                DiagLog.i(TAG, "wired vpn multicast flag present on $dev")
                return
            }
            for (shell in arrayOf(
                arrayOf("su", "-c", "ip link set $dev multicast on"),
                arrayOf("/system/xbin/su", "-c", "ip link set $dev multicast on"),
            )) {
                try {
                    execWithTimeout(shell, 4_000)
                    if (hasMulticastFlag(dev)) {
                        DiagLog.i(TAG, "wired vpn multicast flag repaired on $dev")
                        return
                    }
                } catch (_: Throwable) {
                }
            }
            DiagLog.w(TAG, "wired vpn multicast flag still missing on $dev; mdns queries undeliverable")
        } catch (error: Throwable) {
            DiagLog.w(TAG, "wired vpn multicast check failed: ${error.message}")
        }
    }

    private fun execWithTimeout(shell: Array<String>, timeoutMillis: Long): Int? {
        val proc = Runtime.getRuntime().exec(shell)
        var exit: Int? = null
        var waited = 0L
        while (exit == null && waited < timeoutMillis) {
            Thread.sleep(100)
            waited += 100
            try {
                exit = proc.exitValue()
            } catch (_: IllegalThreadStateException) {
            }
        }
        if (exit == null) proc.destroy()
        return exit
    }

    private fun hasMulticastFlag(dev: String): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("ip", "link", "show", dev))
            var exited = false
            var waited = 0L
            while (!exited && waited < 2_000L) {
                Thread.sleep(100)
                waited += 100
                try {
                    proc.exitValue()
                    exited = true
                } catch (_: IllegalThreadStateException) {
                }
            }
            if (!exited) {
                proc.destroy()
                return false
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            out.contains("MULTICAST")
        } catch (_: Throwable) {
            false
        }
    }

    private fun findTunInterface(): String? {
        val dev = File("/proc/net/dev")
        return dev.takeIf { it.canRead() }?.bufferedReader()?.useLines { lines ->
            lines.map { it.substringBefore(':').trim() }
                .firstOrNull { it.startsWith("tun") }
        }
    }

    private fun hasFe80Route(dev: String): Boolean {
        val route = File("/proc/net/ipv6_route")
        return route.takeIf { it.canRead() }?.bufferedReader()?.useLines { lines ->
            lines.any { line ->
                val fields = line.trim().split(Regex("\\s+"))
                fields.size >= 10 &&
                    fields[0] == "fe800000000000000000000000000000" &&
                    fields[1] == "40" &&
                    fields[9] == dev
            }
        } ?: false
    }
}
