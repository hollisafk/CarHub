package io.github.gcbond.openhc.common

/**
 * 外置蓝牙 dongle 的独占租约。
 *
 * 合并包里 CarPlay（DiPlay 侧）和 HiCar（OpenHC 侧）各有一套完全独立的外置蓝牙协议栈：
 *
 * - CarPlay：`com.shilapi.xcertplay.usbbt.UsbBtStandby` → `UsbBtBootstrapStream`（自己的 HCI/RFCOMM/iAP2 服务端）
 * - HiCar：`io.github.gcbond.openhc.usb.UsbBluetooth` → `UsbBtController`（自己的 HCI/广播/HFP）
 *
 * 两套栈都要 `claimInterface(force = true)` 同一个 USB dongle，同一进程里谁后 claim 谁把对方踢掉，
 * 但被踢的那一侧并不知道自己已经失效——表现就是「单独装 CarPlay 能连，装成合并包就连不上」：
 * HiCar 的前台服务（或开机自启/插拔拉起）先占着 dongle，CarPlay 再进来就 claim 不到接口。
 *
 * 这里做一份进程内的单一真值：谁开始用 dongle 谁 acquire，acquire 时把另一侧真的停掉（不是只改显示），
 * 用完 release。两侧的停止动作由 Application 在启动时注册进来，避免 common 反向依赖上层模块。
 */
object UsbDongleLease {

    const val CARPLAY = "carplay"

    const val HICAR = "hicar"

    /** 交接时等对方释放 USB 接口的上限，别把调用线程卡太久。 */
    private const val HANDOFF_JOIN_MILLIS = 3_000L

    /** 交接后等 USB 栈稳定的时间：close 之后立刻 openDevice 会返回 null。 */
    private const val HANDOFF_SETTLE_MILLIS = 400L

    private val lock = Any()

    private val stops = LinkedHashMap<String, () -> Unit>()

    @Volatile
    private var holder: String? = null

    /** 当前持有者，[CARPLAY] / [HICAR] / null。 */
    val owner: String?
        get() = holder

    /** 由 Application 在进程启动时注册：`stop` 必须是「真的把这侧协议栈停掉、释放 USB 接口」。 */
    fun register(who: String, stop: () -> Unit) {
        synchronized(lock) { stops[who] = stop }
    }

    /**
     * 拿到 dongle 的使用权。若另一侧正持有，先把它真的停掉再接手。
     * 返回被停掉的另一侧（null 表示没有冲突）。
     */
    fun acquire(who: String): String? {
        val previous = synchronized(lock) {
            val prev = holder
            holder = who
            prev
        }
        if (previous == null || previous == who) return null
        val stop = synchronized(lock) { stops[previous] }
        if (stop == null) return previous

        // 对方的 stop 里会做 USB 关闭/线程收敛，放到独立线程里跑，避免卡住调用方（往往是主线程）。
        val worker = Thread({
            runCatching { stop() }.onFailure {
                android.util.Log.w("UsbDongleLease", "停掉 $previous 的 dongle 栈失败：${it.message}")
            }
        }, "usbdongle-handoff-$previous")
        worker.isDaemon = true
        worker.start()
        runCatching { worker.join(HANDOFF_JOIN_MILLIS) }
        // USB 接口刚 releaseInterface/close 之后，内核与 USB core 还要一小段时间才允许
        // 重新 openDevice（否则 UsbManager.openDevice 直接返回 null）。这里给个冷静期。
        runCatching { Thread.sleep(HANDOFF_SETTLE_MILLIS) }
        android.util.Log.i("UsbDongleLease", "dongle 使用权 $previous → $who")
        return previous
    }

    /** 用完就还，只有持有者自己能还。 */
    fun release(who: String) {
        synchronized(lock) { if (holder == who) holder = null }
    }

    /** 给诊断页/日志用的一句话。 */
    fun describe(): String = when (holder) {
        CARPLAY -> "CarPlay"
        HICAR -> "HiCar"
        else -> "无"
    }
}
