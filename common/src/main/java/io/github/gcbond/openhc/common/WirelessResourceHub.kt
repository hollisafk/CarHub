package io.github.gcbond.openhc.common

import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * 四端（HiCar / CarPlay / CarLink / 亿连）共用的无线资源协调器。
 *
 * 解决什么问题：
 *
 * - 四端各自会开 Wi-Fi 热点 / P2P 组 / 系统蓝牙广播，这些资源全车机只有一份（单射频 Wi-Fi 芯片、
 *   系统蓝牙同一时刻只能有一路广播），跨模块没有任何锁；
 * - 从一端点「‹ 首页」回入口页时，HiCar 的无线连接、CarPlay 的会话服务、CarLink 的 P2P 组
 *   此前都还在后台跑，再进另一端两边同时占着热点和蓝牙，轻则连不上，重则互相拆组。
 *
 * 这里做一份进程内单一真值，语义和 [ExternalBtHub] 对齐：
 *
 * - 谁要用无线资源谁 [acquire]：把前一侧的停止动作交给单独的交接线程去真停（停热点、拆 P2P 组、
 *   停蓝牙广播、停会话服务），调用方（往往是主线程）立即返回，不再被停顿拖住；
 * - 回到首页 [onHomeShown]：把当前持有者停掉，资源彻底空出来；
 * - 入口真的离开 [shutdown]：停掉自己并归还，幂等；
 * - 新端真正开始占用无线之前，用 [awaitHandoff]（后台线程，可等）或 [isHandoffPending] +
 *   延后重试（主线程，不阻塞）等上一端停稳，保证「先停完、再开始」。
 *
 * 「怎么真停掉」由 [MergedApp] 启动时注册：common 不反向依赖上层模块。
 */
object WirelessResourceHub {

    private const val TAG = "WirelessResourceHub"

    const val HICAR = "hicar"

    const val CARPLAY = "carplay"

    const val CARLINK = "carlink"

    const val EASYCONN = "easyconn"

    /**
     * 停在首页时允许继续占着无线资源的那一侧。
     * null = 首页谁都不占（和 [ExternalBtHub.standbyOwner] 一致）。
     */
    @Volatile
    var standbyOwner: String? = null

    /** 交接时等对方收尾的上限。 */
    private const val HANDOFF_JOIN_MILLIS = 3_000L

    /** 交接后的冷静期：等协议栈、热点和 Wi-Fi 芯片状态落稳再让新的一侧开始。 */
    private const val HANDOFF_SETTLE_MILLIS = 400L

    /** 新端等上一端交接完成的上限（一次 stop 最多 3s + 400ms 冷静期，略留余量）。 */
    const val HANDOFF_WAIT_MILLIS = 3_600L

    private val lock = Object()

    private val stops = LinkedHashMap<String, () -> Unit>()

    /** 所有停止动作串行执行：连续切换时不会出现两个 stop 并发、顺序错乱。 */
    private val handoffThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wireless-handoff").apply { isDaemon = true }
    }

    /** 还没做完的交接数量（同一个 stop 串行执行，计数归零才算无线资源彻底落稳）。 */
    private var pendingHandoffs = 0

    @Volatile
    private var holder: String? = null

    /** 现在是不是停在首页（没有任何入口在用无线资源）。 */
    @Volatile
    var atHome: Boolean = true
        private set

    /** 当前持有者，[CARPLAY] / [HICAR] / [CARLINK] / [EASYCONN] / null。 */
    val owner: String?
        get() = holder

    /** 由 Application 在进程启动时注册：`stop` 必须是「真的把这侧的无线资源停掉」。 */
    fun register(who: String, stop: () -> Unit) {
        synchronized(lock) { stops[who] = stop }
    }

    /**
     * 拿到无线资源的使用权。若另一侧正持有，把它的停止动作交给交接线程去真停（不阻塞调用方），
     * 调用方真正开始占用无线前用 [awaitHandoff] / [isHandoffPending] 等交接收尾。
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
        logInfo("无线资源交给 ${describeOf(who)}：先停掉 ${describeOf(previous)}")
        stopSideAsync(previous)
        return previous
    }

    /** 只归还，不停栈（调用方自己已经停了）。只有持有者自己能还。 */
    fun release(who: String) {
        synchronized(lock) { if (holder == who) holder = null }
    }

    /**
     * 入口真的离开：把这一侧停掉并归还。
     * 幂等：不是持有者时什么都不做，Activity 的 onStop / onDestroy 都挂一遍也没事。
     */
    fun shutdown(who: String) {
        val wasHolder = synchronized(lock) {
            val isHolder = holder == who
            if (isHolder) holder = null
            isHolder
        }
        if (!wasHolder) return
        stopSideAsync(who)
        logInfo("无线资源使用者 ${describeOf(who)} 已停栈并归还（当前：${describe()}）")
    }

    /**
     * 回到首页：把当前持有者停掉并释放（[standbyOwner] 那一侧除外）。
     */
    fun onHomeShown() {
        synchronized(lock) { atHome = true }
        val current = synchronized(lock) { holder } ?: return
        if (current == standbyOwner) {
            logInfo("首页：保留 ${describeOf(current)} 的无线资源（不抢占、不停止）")
            return
        }
        shutdown(current)
    }

    /**
     * 本端现在能不能动无线资源：无人持有（首页 / 冷启动）或正是本端。
     * 别的模块占着时，后台触发的自动连接、蓝牙重置这类动作要先让路。
     */
    fun canUseRadio(who: String): Boolean {
        val current = synchronized(lock) { holder }
        return current == null || current == who
    }

    /** 系统蓝牙被整体重置（adapter.disable / enable）前问一下：只有无线资源还归本端或无人持有才允许。 */
    fun allowBluetoothReset(who: String): Boolean = canUseRadio(who)

    /** 现在是不是本端持有无线资源（给各端判断要不要做蓝牙层面的重置/抢占用）。 */
    fun isHeldBy(who: String): Boolean = holder == who

    /**
     * 本端是否还在等上一端交接完（本端已持有，但旧端的停止动作还没收尾）。
     * 主线程上拿到 true 不要阻塞等待：延后几十毫秒重试本端的启动动作即可。
     */
    fun isHandoffPending(who: String): Boolean = synchronized(lock) {
        pendingHandoffs > 0 && holder == who
    }

    /**
     * 在后台线程上等交接收尾（本端持有且 [pendingHandoffs] 归零）。
     * 返回 true 表示可以开始占用无线；false 表示等超时、被别的端抢走，或在主线程上调用（不阻塞主线程）。
     */
    fun awaitHandoff(who: String, timeoutMillis: Long = HANDOFF_WAIT_MILLIS): Boolean {
        if (onMainThread()) return !isHandoffPending(who)
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        synchronized(lock) {
            while (pendingHandoffs > 0 && holder == who) {
                val remainNanos = deadline - System.nanoTime()
                if (remainNanos <= 0) return false
                try {
                    lock.wait((remainNanos / 1_000_000L).coerceAtLeast(1L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return holder == who && pendingHandoffs == 0
        }
    }

    /** 主线程上不做阻塞等待；单测 JVM 里没有 Looper，按后台线程处理。 */
    private fun onMainThread(): Boolean = try {
        Looper.myLooper() == Looper.getMainLooper()
    } catch (_: Throwable) {
        false
    }

    /** 给诊断页/日志用的一句话。 */
    fun describe(): String = describeOf(holder)

    /** 单测用：等交接线程清空后复位单例状态，避免用例之间互相污染。 */
    internal fun resetForTests() {
        val deadline = System.nanoTime() + 5_000_000_000L
        synchronized(lock) {
            while (pendingHandoffs > 0 && System.nanoTime() < deadline) {
                try {
                    lock.wait(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            stops.clear()
            holder = null
            pendingHandoffs = 0
            atHome = true
            standbyOwner = null
        }
    }

    private fun logInfo(message: String) {
        try { Log.i(TAG, message) } catch (_: Throwable) { }
    }

    private fun logWarn(message: String) {
        try { Log.w(TAG, message) } catch (_: Throwable) { }
    }

    private fun describeOf(who: String?): String = when (who) {
        HICAR -> "HiCar"
        CARPLAY -> "CarPlay"
        CARLINK -> "CarLink"
        EASYCONN -> "亿连"
        else -> "无"
    }

    /** 把停止动作排进交接线程；调用方（可能是主线程）立即返回。 */
    private fun stopSideAsync(who: String) {
        val stop = synchronized(lock) { stops[who] } ?: return
        synchronized(lock) { pendingHandoffs++ }
        handoffThread.execute {
            try {
                stopSide(who, stop)
            } finally {
                synchronized(lock) {
                    pendingHandoffs--
                    lock.notifyAll()
                }
            }
        }
    }

    /** 在交接线程里真停掉某一侧：单个 stop 最多等 3s，再给 400ms 冷静期。 */
    private fun stopSide(who: String, stop: () -> Unit) {
        val worker = Thread({
            runCatching { stop() }.onFailure {
                logWarn("停掉 ${describeOf(who)} 的无线资源失败：${it.message}")
            }
        }, "wireless-stop-$who")
        worker.isDaemon = true
        worker.start()
        runCatching { worker.join(HANDOFF_JOIN_MILLIS) }
        if (worker.isAlive) {
            logWarn("停掉 ${describeOf(who)} 超过 ${HANDOFF_JOIN_MILLIS}ms 还没收尾，继续往下走（资源可能没释放干净）")
        }
        // 给 Wi-Fi 芯片、热点和蓝牙栈一点冷静期，再让新的一侧开始。
        runCatching { Thread.sleep(HANDOFF_SETTLE_MILLIS) }
        logInfo("无线资源已从 ${describeOf(who)} 释放")
    }
}
