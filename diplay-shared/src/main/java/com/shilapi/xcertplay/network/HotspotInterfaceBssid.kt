package com.shilapi.xcertplay.network

import io.github.gcbond.openhc.common.LinkLocalMac
import java.net.Inet6Address
import java.net.NetworkInterface

internal object HotspotInterfaceBssid {
    fun read(interfaceName: String?): String? {

        if (interfaceName.isNullOrBlank()) return null
        return try {
            val network = NetworkInterface.getByName(interfaceName) ?: return null
            if (!network.isUp || network.isLoopback) return null
            val addresses = network.inetAddresses.toList()
                .filterIsInstance<Inet6Address>()
                .map { it.address }
            fromAddresses(addresses)
        } catch (_: Exception) {
            null
        }
    }

    fun describe(interfaceName: String?): String {
        if (interfaceName.isNullOrBlank()) return "the group interface could not be named"
        return try {
            val network = NetworkInterface.getByName(interfaceName)
                ?: return "interface $interfaceName is gone"
            val linkLocal = network.inetAddresses.toList()
                .filterIsInstance<Inet6Address>()
                .filter { it.isLinkLocalAddress }
            describeLinkLocal(interfaceName, linkLocal.map { it.address })
        } catch (e: Exception) {
            "interface $interfaceName could not be read (${e.message})"
        }
    }

    fun describeLinkLocal(interfaceName: String, linkLocal: List<ByteArray>): String =
        LinkLocalMac.describeLinkLocal(interfaceName, linkLocal)

    fun fromAddresses(addresses: List<ByteArray>): String? =
        LinkLocalMac.fromAddresses(addresses)

    fun decode(address: ByteArray): String? =
        LinkLocalMac.decode(address)
}
