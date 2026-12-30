package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.util.concurrent.atomic.AtomicInteger

/**
 * 投屏期间的 WiFi 保活 + 扫描时刻记录。
 *
 * 为什么要它：安卓 8.x 的车机在投屏时空口由系统管，射频会周期性休眠去扫扫描（定位、后台应用都会触发），
 * 一次离开投屏信道 0.1～0.5 秒。TCP 数据一个字节都没丢，只是晚到，但音频缓冲一薄就必然放空。
 * 这里在投屏期间持一把高性能 WiFi 锁（[WifiManager.WIFI_MODE_FULL_HIGH_PERF]），
 * 并把系统报告「扫描完成」的时刻写进诊断日志 —— 和 `OpenHC-Audio` 的放空日志对一下时间戳，
 * 就能确认放空到底是不是扫描造成的，不用靠猜。
 *
 * 锁（[begin] / [end]）按引用计数配对，投屏中途重连不会重复加锁、也不会漏放。
 * 安卓 10 起这把锁只对前台应用有效（本项目本来就是前台服务在跑）；拿不到也照样继续，只是没优化。
 */
object WifiProjectionGuard {

    private const val TAG = "OpenHC-WifiGuard"

    private const val LOCK_TAG = "OpenHC:WirelessProjection"

    private val depth = AtomicInteger(0)

    private var lock: WifiManager.WifiLock? = null
    private var receiver: BroadcastReceiver? = null

    /** 投屏开始（或又一路投屏开始）时调用。可重入。任意线程调用。 */
    @Synchronized
    fun begin(context: Context) {
        val now = depth.incrementAndGet()
        val app = context.applicationContext ?: context
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: run {
            DiagnosticLog.log(TAG, "系统没有 WiFi 服务，跳过防休眠")
            return
        }
        if (now > 1) {
            DiagnosticLog.log(TAG, "投屏还在继续（第 $now 层），WiFi 高性能锁和扫描监听保持不动")
            return
        }
        acquireLock(wifi)
        watchScans(app)
    }

    /** 投屏结束（或一路结束）时调用。可重入，计数归零才真正放锁。任意线程调用。 */
    @Synchronized
    fun end(context: Context) {
        // 不能用 AtomicInteger.updateAndGet：它是 Java 8 / API 24 才有的方法，传进去的 lambda 会变成一个
        // 实现 java.util.function.IntUnaryOperator 的类，安卓 7.0 以下没有这个接口——类一加载就抛
        // NoClassDefFoundError（安卓 5.1 车机实测：连接一收尾整个进程就闪退）。方法本身是 @Synchronized，
        // 普通读改写就够。
        val current = depth.get()
        val now = if (current > 0) current - 1 else 0
        depth.set(now)
        if (now > 0) {
            DiagnosticLog.log(TAG, "投屏还有 $now 层在用，先不放 WiFi 锁")
            return
        }
        val app = context.applicationContext ?: context
        unwatchScans(app)
        releaseLock()
    }

    /** 不配对地强制收尾（连接彻底断开时兜底）。 */
    @Synchronized
    fun reset(context: Context) {
        depth.set(0)
        val app = context.applicationContext ?: context
        unwatchScans(app)
        releaseLock()
    }

    /** 现在是不是拿着锁（给日志用）。 */
    val holding: Boolean get() = lock?.isHeld == true

    private fun acquireLock(wifi: WifiManager) {
        if (lock?.isHeld == true) return
        val mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        try {
            val created = wifi.createWifiLock(mode, LOCK_TAG)
            created.acquire()
            lock = created
            DiagnosticLog.log(
                TAG,
                "投屏期间已持高性能 WiFi 锁（WIFI_MODE_FULL_HIGH_PERF = $mode），系统 WiFi 射频不会周期性休眠",
            )
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "拿不到高性能 WiFi 锁：${e.javaClass.simpleName}：${e.message}（不影响投屏，只是没优化）")
        }
    }

    private fun releaseLock() {
        val held = lock ?: return
        lock = null
        try {
            if (held.isHeld) held.release()
            DiagnosticLog.log(TAG, "投屏结束，已放开高性能 WiFi 锁")
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "放开 WiFi 锁失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    /**
     * 监听系统「扫描完成」：只记时刻，不主动发起扫描。
     *
     * 放空日志（`OpenHC-Audio` 的 Starved）和这里的 `系统 WiFi 扫描完成` 时间对得上，就说明是扫描抢了空口。
     */
    private fun watchScans(app: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
                val count = try {
                    @Suppress("DEPRECATION")
                    @SuppressLint("MissingPermission") // 只统计热点数；下方 catch (RuntimeException) 兜底 SecurityException
                    (context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                        ?.scanResults?.size
                } catch (e: RuntimeException) {
                    null
                }
                DiagnosticLog.log(TAG, "系统 WiFi 扫描完成${count?.let { "（拿到 $it 个热点）" } ?: ""}，投屏信道此刻可能短暂离开")
            }
        }
        try {
            app.registerReceiver(r, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
            receiver = r
            DiagnosticLog.log(TAG, "已开始记录系统 WiFi 扫描时刻（只为和音频放空日志对照）")
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "注册 WiFi 扫描监听失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun unwatchScans(app: Context) {
        val r = receiver ?: return
        receiver = null
        try {
            app.unregisterReceiver(r)
        } catch (e: RuntimeException) {
            // 没注册成功或已经注销：忽略。
        }
    }
}
