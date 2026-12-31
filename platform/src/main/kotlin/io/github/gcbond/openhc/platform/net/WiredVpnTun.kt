package io.github.gcbond.openhc.platform.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.util.concurrent.CountDownLatch

/**
 * CarPlay 有线 NCM 桥使用的 fe80::/64 TUN 门面。
 *
 * 与 HiCar 的 IPv4 会话 TUN 共用全应用唯一的 [WiredVpnService]：
 * 通过 [WiredVpnService.ACTION_LINK_LOCAL_BIND] 绑定并建 link-local TUN，
 * 关闭时解绑，服务随之销毁，不需要 startService，也不受 Android 8+ 后台启动限制。
 */
object WiredVpnTun {
    const val EXTRA_LINK_LOCAL = "link_local"
    const val DEFAULT_LINK_LOCAL = LinkLocalTun.DEFAULT_LINK_LOCAL

    private val lock = Any()
    private var established: ParcelFileDescriptor? = null
    private var boundService: WiredVpnService? = null
    private var connection: ServiceConnection? = null
    private var appContext: Context? = null
    private var lastFailure: String? = null
    private var currentLatch: CountDownLatch? = null
    private var generation = 0

    fun hasResidual(): Boolean = synchronized(lock) { established != null || boundService != null }

    fun lastFailure(): String? = synchronized(lock) { lastFailure ?: boundService?.linkLocalFailure }

    fun tunDevicePresent(): Boolean = LinkLocalTun.tunDevicePresent()

    /** 请求建立 link-local TUN，返回在建立完成（成功或失败）时倒数的 latch。应在后台线程调用。 */
    fun request(context: Context, linkLocal: String = DEFAULT_LINK_LOCAL): CountDownLatch {
        val app = context.applicationContext ?: context
        val latch = CountDownLatch(1)
        val gen = synchronized(lock) {
            generation++
            established?.let { runCatching { it.close() } }
            established = null
            lastFailure = null
            boundService = null
            connection?.let { old -> runCatching { appContext?.unbindService(old) } }
            connection = null
            appContext = app
            currentLatch = latch
            generation
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = (binder as? WiredVpnService.LinkLocalBinder)?.service
                if (service == null) {
                    finishFailure("绑定到的不是本应用的 WiredVpnService", gen, latch)
                    return
                }
                // 回调在主线程，建 TUN 与 prepare() 可能阻塞，挪到后台线程。
                Thread {
                    try {
                        val fd = service.establishLinkLocalTun(linkLocal)
                        synchronized(lock) {
                            if (gen == generation) {
                                boundService = service
                                lastFailure = service.linkLocalFailure
                                if (fd != null) {
                                    established?.let { runCatching { it.close() } }
                                    established = fd
                                }
                            }
                            if (gen != generation || fd == null) runCatching { fd?.close() }
                        }
                    } catch (e: Throwable) {
                        finishFailure("建立 link-local TUN 异常: ${e.javaClass.simpleName}: ${e.message}", gen, latch)
                    } finally {
                        latch.countDown()
                    }
                }.start()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) { boundService = null }
            }
        }
        val bound = try {
            app.bindService(
                Intent(app, WiredVpnService::class.java).setAction(WiredVpnService.ACTION_LINK_LOCAL_BIND),
                conn,
                Context.BIND_AUTO_CREATE,
            )
        } catch (e: RuntimeException) {
            finishFailure("绑定 WiredVpnService 异常: ${e.javaClass.simpleName}: ${e.message}", gen, latch)
            false
        }
        if (bound) {
            synchronized(lock) { connection = conn }
        } else {
            finishFailure("绑定 WiredVpnService 失败（清单里没有声明服务？）", gen, latch)
        }
        return latch
    }

    fun awaitTun(timeoutMillis: Long): ParcelFileDescriptor? {
        synchronized(lock) { currentLatch }?.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        return synchronized(lock) { established }
    }

    fun shutdownTun() {
        synchronized(lock) {
            generation++
            established?.let { runCatching { it.close() } }
            established = null
            lastFailure = null
            connection?.let { old -> runCatching { appContext?.unbindService(old) } }
            connection = null
            boundService = null
            appContext = null
        }
    }

    /** 启动残留清理：关存量 TUN、解绑；仅在确认服务由本门面持有时才 stopService。 */
    fun stop(context: Context) {
        val hadService = synchronized(lock) { boundService != null }
        shutdownTun()
        if (hadService) {
            runCatching { context.stopService(Intent(context, WiredVpnService::class.java)) }
        }
    }

    private fun finishFailure(reason: String, gen: Int, latch: CountDownLatch) {
        synchronized(lock) { if (gen == generation) lastFailure = reason }
        latch.countDown()
    }
}
