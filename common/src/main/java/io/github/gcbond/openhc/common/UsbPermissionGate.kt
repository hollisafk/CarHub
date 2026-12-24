package io.github.gcbond.openhc.common

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * 同一个 USB 设备上只允许一条 dongle 栈去 requestPermission。
 *
 * `UsbManager.requestPermission()` 的回执只会回给「最后一次注册」的 PendingIntent。
 * 合并包里 CarPlay（`com.shilapi.xcertplay.usbbt`）和 HiCar（`io.github.gcbond.openhc.usb`）
 * 同时请求同一个 dongle 的权限时，必有一方收不到回执，只能干等到超时。
 *
 * 这里做进程内串行（按 USB 设备区分）：后到的一方先等前一方把权限拿到手，再决定要不要自己请求。
 * 权限本身是按应用授予的，任意一方拿到，两边都算已授权。
 */
object UsbPermissionGate {

    private val lock = Object()
    private val holders = HashMap<Int, String>()

    const val CARPLAY = "carplay"
    const val HICAR = "hicar"

    /** 当前正在为 [device] 请求权限的一方，没有时为 null。 */
    fun requesting(device: UsbDevice): String? = synchronized(lock) { holders[device.deviceId] }

    fun granted(context: Context, device: UsbDevice): Boolean =
        try {
            (context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager)
                ?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }

    /**
     * 等别人把权限拿下来（最多 [timeoutMillis]）。
     * 返回 true 表示现在已授权；false 表示没人持有请求，或等到超时，调用方可以自己去请求。
     */
    fun awaitShared(context: Context, device: UsbDevice, timeoutMillis: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (granted(context, device)) return true
            if (requesting(device) == null) return false
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return granted(context, device)
    }

    /** 占住 [device] 的请求权，成功返回 true。 */
    fun enter(who: String, device: UsbDevice): Boolean = synchronized(lock) {
        val key = device.deviceId
        if (holders[key] == null) {
            holders[key] = who
            true
        } else {
            false
        }
    }

    fun leave(who: String, device: UsbDevice) = synchronized(lock) {
        if (holders[device.deviceId] == who) holders.remove(device.deviceId)
    }
}
