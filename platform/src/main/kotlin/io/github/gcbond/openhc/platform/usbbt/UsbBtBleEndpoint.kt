package io.github.gcbond.openhc.platform.usbbt

import android.content.Context
import java.util.UUID

/**
 * 「外置蓝牙只做 BLE 广播 + GATT 服务端」的最小装配。
 *
 * HiCar 那套 [io.github.gcbond.openhc.usb.UsbBluetooth] 把自己和 nearby 会话绑在一起，
 * CarLink 只要广播和 GATT 两块，所以这里抽一个不带会话层的装配器：
 * 起栈 → 挂 [GattProfile] → 按调用方给的字节开广播 / 停广播 / 推通知。
 *
 * 谁来管 dongle 独占、USB 权限、投屏共存，仍然由调用方（各自的入口）决定。
 */
class UsbBtBleEndpoint(
    context: Context,
    private val profileFactory: (deviceName: String) -> GattProfile,
    private val log: (String) -> Unit,
) {

    private val appContext = context.applicationContext

    @Volatile
    private var controller: UsbBtController? = null

    @Volatile
    private var host: UsbBtHost? = null

    val bdAddress: String?
        get() = controller?.info?.bdAddress

    val isReady: Boolean
        get() = host != null

    /** 拉栈并挂好 GATT 服务端。阻塞（HCI 初始化要逐条等回执），别在主线程调用。 */
    fun start(dongle: UsbBtDongle, localName: String, discoverable: Boolean = true): UsbBtController.StartResult {
        stop()
        val ctrl = UsbBtController(appContext) { line -> log(line) }
        return when (val result = ctrl.start(dongle, localName, discoverable)) {
            is UsbBtController.StartResult.Started -> {
                controller = ctrl
                host = UsbBtHost(ctrl, { line -> log(line) }, UsbBtHost.LinkKeyStore.NONE, profileFactory)
                result
            }

            else -> {
                ctrl.stop()
                result
            }
        }
    }

    /** 开广播。两个参数都是拼好的空口数据（含各自的长度/类型字节）。 */
    fun advertise(advData: ByteArray, scanResponseData: ByteArray = ByteArray(0)): Boolean =
        controller?.startLeAdvertising(advData, scanResponseData) ?: false

    fun stopAdvertising(): Boolean = controller?.stopLeAdvertising() ?: false

    fun restartAdvertisingIfWanted() {
        controller?.restartAdvertisingIfWanted()
    }

    /** 给一条已经连上的 LE 链路推特征值。 */
    fun notify(peer: String, characteristic: UUID, value: ByteArray): Boolean =
        host?.attServer()?.notify(peer, characteristic, value) ?: false

    fun mtuOf(peer: String): Int = host?.attServer()?.mtuOf(peer) ?: 23

    fun connectedPeers(): List<String> = host?.attServer()?.connectedPeers() ?: emptyList()

    fun setProjectionActive(active: Boolean) {
        controller?.setProjectionActive(active)
    }

    fun stop() {
        host?.shutdown()
        host = null
        controller?.stop()
        controller = null
    }
}
