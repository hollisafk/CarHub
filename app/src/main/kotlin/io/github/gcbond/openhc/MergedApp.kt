package io.github.gcbond.openhc
import android.content.Intent
import io.github.gcbond.openhc.common.CarHubPrefs

import com.shilapi.diplay.lite.LiteRuntime

/**
 * 合并版唯一的 Application：四端共用一个进程入口。
 *
 * - HiCar（OpenHC）：全局调度、崩溃处理、无线/有线控制器都在父类 [OpenHcApp] 里；
 * - CarPlay（DiPlay Lite）：日志会话、设备码、协议阶段日志在 [LiteRuntime] 里；
 * - CarLink（领克/吉利，API 22 起）：[com.lynkco.carlink.LynkcoCarLinkApp.install]；
 * - 亿连（EasyConn / CarbitLink）：自研模块，随 Hub 入口按需拉起，无独立 Application 装配。
 *
 * 公共底座（主题、偏好、日志、通知渠道、外置蓝牙租约、按端设置）在 common 模块，
 * 各端初始化互不依赖，各自只登记一次。
 */
class MergedApp : OpenHcApp() {

    override fun onCreate() {
        super.onCreate()
        seedSharedBluetoothSource()
        registerUsbDongleLease()
        registerWirelessResourceLease()
        // 应用内自动更新（GitHub Releases）：只装配应用上下文，真正的检查由首页/设置页触发。
        io.github.gcbond.openhc.update.UpdateManager.install(this)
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
     * 无线资源（Wi-Fi 热点 / P2P 组 / 系统蓝牙广播 / 无线会话服务）在四端之间也一样只有一份：
     * 进入任一端时由 [io.github.gcbond.openhc.common.WirelessResourceHub.acquire] 先把前一侧真的停掉，
     * 回首页时统一停掉当前侧。这里注册每一侧「怎么真的停掉」。
     */
    private fun registerWirelessResourceLease() {
        // HiCar：停掉无线调度（收尾当前连接、关热点、停 BLE 广播）。
        io.github.gcbond.openhc.common.WirelessResourceHub.register(
            io.github.gcbond.openhc.common.WirelessResourceHub.HICAR,
        ) {
            wireless.stop()
        }
        // CarPlay：停会话前台服务（onDestroy 会关控制器、拆热点、恢复网络）。
        io.github.gcbond.openhc.common.WirelessResourceHub.register(
            io.github.gcbond.openhc.common.WirelessResourceHub.CARPLAY,
        ) {
            stopService(Intent(this, com.shilapi.diplay.lite.LiteSessionService::class.java))
        }
        if (android.os.Build.VERSION.SDK_INT >= 22) {
            // CarLink：停协议栈（BLE 广播、会话服务、Wi-Fi 传输）并停掉常驻前台服务。
            io.github.gcbond.openhc.common.WirelessResourceHub.register(
                io.github.gcbond.openhc.common.WirelessResourceHub.CARLINK,
            ) {
                com.lynkco.carlink.LynkcoCarLinkApp.app.carLinkManager.stop()
                stopService(Intent(this, com.lynkco.carlink.service.CarLinkForegroundService::class.java))
            }
            // 亿连：停当前 Activity 持有的管理器（热点 / P2P / 蓝牙 SDP / mDNS 会话）。
            io.github.gcbond.openhc.common.WirelessResourceHub.register(
                io.github.gcbond.openhc.common.WirelessResourceHub.EASYCONN,
            ) {
                com.carhub.easyconn.EasyConnManager.activeStop?.invoke()
            }
        }
    }

    /**
     * 外置蓝牙已抽成公共设置（[io.github.gcbond.openhc.common.BluetoothPrefs]）。
     * 第一次启动时把两份旧设置滚过来：任一处开着就算开，之后只认公共那一条。
     */
    private fun seedSharedBluetoothSource() {
        val openhc = CarHubPrefs.of(this, "openhc-settings")
            .getBoolean("external_bluetooth", false)
        val diplay = CarHubPrefs.of(this, "diplay_lite")
            .getBoolean("usb_bt_dongle", false)
        io.github.gcbond.openhc.common.BluetoothPrefs.seedIfAbsent(this, openhc || diplay)
    }
}
