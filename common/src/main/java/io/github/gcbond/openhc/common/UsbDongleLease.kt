package io.github.gcbond.openhc.common

/**
 * 旧的 dongle 租约名字，保留成薄壳转调 [ExternalBtHub]。
 *
 * 三侧的调用点（`MergedApp` / `LiteApp` / `UsbBtStandby` / `UsbBluetooth` / `DongleBleDiscovery`）
 * 曾经直接用这个类，改成 [ExternalBtHub] 之后留一层别名，避免一次性动所有调用点。
 * 新代码请直接用 [ExternalBtHub]：它还管「入口离开就释放」和「回首页交接」。
 */
@Deprecated("用 io.github.gcbond.openhc.common.ExternalBtHub", ReplaceWith("ExternalBtHub"))
object UsbDongleLease {

    const val CARPLAY = ExternalBtHub.CARPLAY

    const val HICAR = ExternalBtHub.HICAR

    const val CARLINK = ExternalBtHub.CARLINK

    val owner: String?
        get() = ExternalBtHub.owner

    fun register(who: String, stop: () -> Unit) = ExternalBtHub.register(who, stop)

    fun acquire(who: String): String? = ExternalBtHub.acquire(who)

    fun release(who: String) = ExternalBtHub.release(who)

    fun describe(): String = ExternalBtHub.describe()
}
