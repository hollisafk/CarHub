package io.github.gcbond.openhc

import com.shilapi.diplay.lite.LiteRuntime

/**
 * 合并版唯一的 Application。
 *
 * - OpenHC（HiCar）的全局调度、崩溃处理、无线/有线控制器都在父类 [OpenHcApp] 里；
 * - DiPlay Lite（CarPlay）的日志会话、设备码、协议阶段日志在 [LiteRuntime] 里。
 *
 * 两者初始化互不依赖，谁先谁后都不影响；各自都只登记一次。
 */
class MergedApp : OpenHcApp() {

    override fun onCreate() {
        super.onCreate()
        seedSharedBluetoothSource()
        LiteRuntime.initialize(this)
    }

    /**
     * 外置蓝牙已抽成公共设置（[io.github.gcbond.openhc.common.BluetoothPrefs]）。
     * 第一次启动时把两份旧设置滚过来：任一处开着就算开，之后只认公共那一条。
     */
    private fun seedSharedBluetoothSource() {
        val openhc = getSharedPreferences("openhc-settings", MODE_PRIVATE)
            .getBoolean("external_bluetooth", false)
        val diplay = getSharedPreferences("diplay_lite", MODE_PRIVATE)
            .getBoolean("usb_bt_dongle", false)
        io.github.gcbond.openhc.common.BluetoothPrefs.seedIfAbsent(this, openhc || diplay)
    }
}
