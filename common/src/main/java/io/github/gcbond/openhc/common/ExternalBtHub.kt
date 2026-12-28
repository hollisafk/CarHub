package io.github.gcbond.openhc.common

import android.util.Log

/**
 * 外置蓝牙 dongle 的公共管理器：合并包里 HiCar / CarPlay / CarLink 谁用这根 dongle，
 * 统一由这里记账、交接、释放。
 *
 * 为什么需要它：
 *
 * - 三套用户态栈（CarPlay 的 `UsbBtStandby`、HiCar 的 `UsbBluetooth`、CarLink 的
 *   `DongleBleDiscovery`）都要 `claimInterface(force = true)` 同一根 USB dongle，
 *   同一进程里谁后 claim 谁把对方踢掉，而被踢的那一侧并不知道自己已经失效；
 * - 更常见的是「切走了不放手」：从 CarLink 回首页只是 `finish()`，dongle 栈（HCI + LE 广播
 *   + ATT 服务端）一直在跑，占着 USB 接口和 2.4G 空口，后面 HiCar 自启 / CarPlay standby
 *   再进来就撞上「接口被内核驱动占用」，谁都连不上。
 *
 * 这里做一份进程内单一真值：
 *
 * - 谁要用 dongle 谁 [acquire]；拿的时候把另一侧真的停掉（不是只改显示）；
 * - 入口真的要离开时 [shutdown]：把这一侧停掉并归还；
 * - 回到首页时 [onHomeShown]：把当前持有者停掉，只留 [standbyOwner] 那一侧的待机广播。
 *
 * 三侧的「怎么真停掉」由 Application 启动时注册进来，避免 common 反向依赖上层模块。
 */
object ExternalBtHub {

    private const val TAG = "ExternalBtHub"

    const val CARPLAY = "carplay"

    const val HICAR = "hicar"

    /** CarLink（ICCOA / CarWith）：只用 dongle 做 BLE 广播 + GATT 服务端。 */
    const val CARLINK = "carlink"

    /**
     * 停在首页时允许继续占着 dongle 做待机广播的那一侧。
     *
     * 现在是 null = 「首页谁都不占」：回首页一律把当前持有者停栈并释放，
     * 手机要先进入某个入口，车机才会重新广播。好处是 dongle 的 USB 接口和 2.4G 空口
     * 在首页彻底空出来，再进任何入口都不会撞上「接口被占用」。
     *
     * 想恢复「停在首页保留 HiCar 待机广播」，把它改成 [HICAR] 即可。
     */
    @Volatile
    var standbyOwner: String? = null

    /** 交接时等对方释放 USB 接口的上限，别把调用线程卡太久。 */
    private const val HANDOFF_JOIN_MILLIS = 3_000L

    /** 交接后等 USB 栈稳定的时间：close 之后立刻 openDevice 会返回 null。 */
    private const val HANDOFF_SETTLE_MILLIS = 400L

    private val lock = Any()

    private val stops = LinkedHashMap<String, () -> Unit>()

    @Volatile
    private var holder: String? = null

    /**
     * 现在是不是停在首页（没有任何入口在用 dongle）。
     *
     * 开机自启、插拔 dongle 这类「没人点屏幕」的自动拉起要问一下它：
     * 首页既然定了「谁都不占」，自动拉起就不能偷偷把 dongle 再抢回去。
     */
    @Volatile
    var atHome: Boolean = true
        private set

    /** 当前持有者，[CARPLAY] / [HICAR] / [CARLINK] / null。 */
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
            atHome = false
            val prev = holder
            holder = who
            prev
        }
        if (previous == null || previous == who) return null
        stopSide(previous)
        return previous
    }

    /** 只归还，不停栈（调用方自己已经停了）。只有持有者自己能还。 */
    fun release(who: String) {
        synchronized(lock) { if (holder == who) holder = null }
    }

    /**
     * 入口真的离开：把这一侧停掉并归还 dongle。
     *
     * 幂等：不是持有者时什么都不做，所以 Activity 的 `onStop` 和 `onDestroy` 都挂一遍也没事。
     */
    fun shutdown(who: String) {
        val wasHolder = synchronized(lock) {
            val isHolder = holder == who
            if (isHolder) holder = null
            isHolder
        }
        if (!wasHolder) return
        stopSide(who)
        Log.i(TAG, "dongle 使用者 ${describeOf(who)} 已停栈并归还（当前：${describe()}）")
    }

    /**
     * 回到首页：除了 [standbyOwner] 那一侧的待机广播，其它持有者一律停掉并释放。
     *
     * 这是「切走了还占着 dongle」的第二道保险 —— 光靠 `onDestroy` 不可靠，
     * 老车机上 Activity 退出后不一定马上销毁。
     */
    fun onHomeShown() {
        synchronized(lock) { atHome = true }
        val current = synchronized(lock) { holder } ?: return
        if (current == standbyOwner) {
            Log.i(TAG, "首页：保留 ${describeOf(current)} 的待机广播（不抢占、不停止）")
            return
        }
        shutdown(current)
    }

    /** 给诊断页/日志用的一句话。 */
    fun describe(): String = describeOf(holder)

    private fun describeOf(who: String?): String = when (who) {
        CARPLAY -> "CarPlay"
        HICAR -> "HiCar"
        CARLINK -> "CarLink"
        else -> "无"
    }

    /** 真停掉某一侧的栈：放到独立线程里跑，避免卡住调用方（往往是主线程）。 */
    private fun stopSide(who: String) {
        val stop = synchronized(lock) { stops[who] } ?: return
        val worker = Thread({
            runCatching { stop() }.onFailure {
                Log.w(TAG, "停掉 ${describeOf(who)} 的 dongle 栈失败：${it.message}")
            }
        }, "usbdongle-stop-$who")
        worker.isDaemon = true
        worker.start()
        runCatching { worker.join(HANDOFF_JOIN_MILLIS) }
        if (worker.isAlive) {
            Log.w(TAG, "停掉 ${describeOf(who)} 超过 ${HANDOFF_JOIN_MILLIS}ms 还没收尾，继续往下走（接口可能没释放干净）")
        }
        // USB 接口刚 releaseInterface/close 之后，内核与 USB core 还要一小段时间才允许
        // 重新 openDevice（否则 UsbManager.openDevice 直接返回 null）。这里给个冷静期。
        runCatching { Thread.sleep(HANDOFF_SETTLE_MILLIS) }
        Log.i(TAG, "dongle 使用权已从 ${describeOf(who)} 释放")
    }
}
