package com.shilapi.xcertplay.usbbt

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import io.github.gcbond.openhc.common.UsbPermissionGate

internal object UsbBtSession {
    const val TAG = "DiPlayUsbBt"
    const val PERMISSION_ACTION = "com.shilapi.xcertplay.usbbt.USB_PERMISSION"

    fun manager(context: Context): UsbManager? =
        context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun findDongle(manager: UsbManager): UsbDevice? =
        manager.deviceList.values.firstOrNull { hciInterface(it) != null }

    fun hciInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == 0xe0 && iface.interfaceSubclass == 1 && iface.interfaceProtocol == 1 &&
                interruptInEndpoint(iface) != null
            ) {
                return iface
            }
        }
        val wholeDevice =
            device.deviceClass == 0xe0 && device.deviceSubclass == 1 && device.deviceProtocol == 1
        if (wholeDevice && device.interfaceCount > 0 && interruptInEndpoint(device.getInterface(0)) != null) {
            return device.getInterface(0)
        }
        return null
    }

    private fun interruptInEndpoint(iface: UsbInterface): UsbEndpoint? {
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN) {
                return ep
            }
        }
        return null
    }

    fun deviceLabel(device: UsbDevice): String {
        val base = "%04x:%04x".format(device.vendorId, device.productId)
        if (Build.VERSION.SDK_INT >= 21) {
            val name = device.productName
            if (!name.isNullOrBlank()) return "$base ($name)"
        }
        return base
    }

    fun hasPermission(context: Context, device: UsbDevice): Boolean =
        try {
            manager(context)?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }

    fun awaitPermission(context: Context, device: UsbDevice, timeoutMillis: Long): Boolean {
        val app = context.applicationContext
        if (hasPermission(app, device)) return true
        val usb = manager(app) ?: return false
        // 合并包里 HiCar 的 dongle 栈可能正在请求同一个设备的权限（回执只会给最后一个
        // PendingIntent），这时不抢，等它把权限拿下来再继续。
        if (!UsbPermissionGate.enter(UsbPermissionGate.CARPLAY, device)) {
            if (UsbPermissionGate.awaitShared(app, device, timeoutMillis)) return true
            if (!UsbPermissionGate.enter(UsbPermissionGate.CARPLAY, device)) return hasPermission(app, device)
        }
        try {
        val latch = java.util.concurrent.CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.i(TAG, "usb permission granted=$granted device=${deviceLabel(device)}")
                try {
                    app.unregisterReceiver(this)
                } catch (_: Throwable) {
                }
                latch.countDown()
            }
        }
        val filter = IntentFilter(PERMISSION_ACTION)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "permission receiver register failed: ${e.javaClass.simpleName}")
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                }
            )
        val pi = PendingIntent.getBroadcast(
            app,
            0,
            Intent(PERMISSION_ACTION).setPackage(app.packageName),
            flags,
        )
        usb.requestPermission(device, pi)
        Log.i(TAG, "usb permission requested for ${deviceLabel(device)} (await ${timeoutMillis}ms)")
        // 权限是「整个应用」共享的：HiCar 侧（app/.../usb/UsbBtPermission）也在请求同一个
        // dongle，requestPermission 的回执只会回给最后注册的那个 PendingIntent，
        // 本侧的广播可能永远等不到。所以不能死等广播，边等边复查 hasPermission。
        var done = false
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val slice = (deadline - System.currentTimeMillis()).coerceIn(1L, 250L)
            done = try {
                latch.await(slice, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (done) break
            if (hasPermission(app, device)) break
        }
        try {
            app.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }

        val ok = hasPermission(app, device)
        Log.i(TAG, "usb permission final ok=$ok (broadcast=$granted)")
        if (!ok) {
            Log.w(TAG, "usb permission 未获得（${deviceLabel(device)}）— ROM 未弹窗、用户未授权，或设备已被拔")
        }
        return ok
        } finally {
            UsbPermissionGate.leave(UsbPermissionGate.CARPLAY, device)
        }
    }
}
