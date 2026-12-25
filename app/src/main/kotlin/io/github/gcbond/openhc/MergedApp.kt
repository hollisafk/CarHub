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
        registerUsbDongleLease()
        LiteRuntime.initialize(this)
        // 第三套接收端 CarLink（领克/吉利，只做无线）。它原来有自己的 Application，
        // 合进来以后统一由这里装配。它用到 API 21/22 的 BLE、P2P 能力，安卓 4.1/4.2 上不装。
        if (android.os.Build.VERSION.SDK_INT >= 22) {
            com.lynkco.carlink.LynkcoCarLinkApp.install(this)
        }
    }

    /**
     * 同一根外置蓝牙 dongle 在合并包里有两条互不兼容的用户态栈（CarPlay 的 UsbBtStandby、
     * HiCar 的 UsbBluetooth）。两边各自 claimInterface 会把对方踢掉，所以由这里把各自的
     * 「真的停掉」注册进租约：谁开始用谁 acquire，另一侧就真的被停下并释放 USB 接口。
     *
     * 只装 CarPlay 或只装 HiCar 的单应用包没有这个冲突，合并包才有，所以挂在合并版 Application 上。
     */
    private fun registerUsbDongleLease() {
        // CarPlay 那侧的停止动作在 diplay 模块里注册（LiteRuntime.initialize），
        // 这里只注册 HiCar 这侧：app 模块能看到 UsbBluetooth，看不到 diplay-shared 的 UsbBtStandby。
        io.github.gcbond.openhc.common.UsbDongleLease.register(
            io.github.gcbond.openhc.common.UsbDongleLease.HICAR,
        ) {
            io.github.gcbond.openhc.usb.UsbBluetooth.stop()
        }
        // CarLink 那侧（只借 dongle 做 BLE 广播 + GATT 服务端）：它把活着的实例挂在
        // DongleBleDiscovery.activeStop 上，别的入口要抢 dongle 时从这里真的停掉。
        io.github.gcbond.openhc.common.UsbDongleLease.register(
            io.github.gcbond.openhc.common.UsbDongleLease.CARLINK,
        ) {
            com.lynkco.carlink.protocol.DongleBleDiscovery.activeStop?.invoke()
        }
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
