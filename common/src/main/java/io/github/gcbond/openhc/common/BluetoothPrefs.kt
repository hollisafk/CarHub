package io.github.gcbond.openhc.common

import android.content.Context

/**
 * 外置蓝牙（USB 蓝牙接收器）开关：HiCar 侧和 CarPlay 侧共用同一份，作为公共设置。
 *
 * 原来两端各存一份（OpenHC 在 `AppSettings.externalBluetooth`，DiPlay 在 `usb_bt_dongle`），
 * 同一颗 dongle 会出现「HiCar 认为开着、CarPlay 认为关着」的分裂。现在只有这一个真值：
 * `BluetoothPrefs.external(context)` 读，`BluetoothPrefs.setExternal(context, v)` 写。
 *
 * 入口页（HubActivity）的「公共设置」直接改它；两端设置页里的同名开关也都转发到这里。
 */
object BluetoothPrefs {

    private const val FILE = "brand_bluetooth"
    private const val KEY_EXTERNAL = "external"

    /** 当前是否用外置蓝牙（USB 蓝牙接收器）当蓝牙主机。任意线程可读。 */
    fun external(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EXTERNAL, false)

    /** 改外置蓝牙开关。立刻落盘，两端下次读到的都是新值。 */
    fun setExternal(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXTERNAL, value).apply()
    }

    /** 这份偏好里还没有值时，用旧的两份设置（任一处开着就算开）初始化一次。 */
    fun seedIfAbsent(context: Context, legacy: Boolean) {
        val p = prefs(context)
        if (p.contains(KEY_EXTERNAL)) return
        p.edit().putBoolean(KEY_EXTERNAL, legacy).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
