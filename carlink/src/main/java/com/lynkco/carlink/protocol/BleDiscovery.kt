package com.lynkco.carlink.protocol

/**
 * CarLink 的 BLE 发现层接口。
 *
 * 两条实现：
 * - [BleDiscoveryServer]：车机自带蓝牙（系统栈，`BluetoothLeAdvertiser` + `openGattServer`）
 * - [DongleBleDiscovery]：USB 外置蓝牙（自建 HCI/ATT 栈，见 `platform/usbbt`）
 *
 * 上层（[com.lynkco.carlink.carlink.CarLinkManager]）只认这个接口，用哪颗蓝牙由 [BleDiscoveryRouter] 决定。
 */
interface BleDiscovery {

    /** 当前展示给车主的配对码（重连用 000000 时看 [effectiveAuthPin]）。 */
    val currentPin: String

    /** 手机这次来是不是「重连免确认」模式。 */
    val lastReconnectZeroPin: Boolean

    /** 最近一次 BLE 握手里手机报的厂商 / 机型。 */
    val lastPhoneManufacturer: String

    val lastPhoneModel: String

    /** 实际用于校验的配对码。 */
    val effectiveAuthPin: String

    /** 广播是否已经在跑。 */
    val advertisingRunning: Boolean

    /**
     * 这条通道起不来时的回调（原因文字）。
     *
     * 只有外置 dongle 那条路会真的用到：没插 dongle、没 USB 权限、claimInterface 失败等。
     * [BleDiscoveryRouter] 靠它自动退回系统蓝牙，免得车主「开了外置蓝牙忘了插」时完全搜不到车机。
     */
    var onUnavailable: ((String) -> Unit)?

    fun start()

    fun stop()

    fun pauseForActiveSession()

    fun resumeAfterSession()

    fun restartAdvertise(regeneratePin: Boolean = true)

    fun diagnosticSnapshot(): String
}
