package io.github.gcbond.openhc

import android.app.PendingIntent
import android.content.Intent
import android.os.IBinder
import io.github.gcbond.openhc.common.CarHubForegroundService
import io.github.gcbond.openhc.platform.compat.DiagLog

/**
 * HiCar 有线/无线投屏共用的前台服务骨架：前台状态与通知走公共 [CarHubForegroundService]，
 * 这里只补「控制器状态驱动前台生命周期」这一层，连接调度由各自的 Controller 负责。
 *
 * 类型是 connectedDevice（安卓 14 起必须声明类型，并要求满足运行时前置条件之一；
 * 本应用靠清单里的 CHANGE_NETWORK_STATE 满足）。
 */
abstract class BaseForegroundService : CarHubForegroundService() {

    /** 日志标签。 */
    protected abstract val logTag: String

    /** 调度是否要求留在前台。 */
    protected abstract val wantsForeground: Boolean

    /** 服务是否真的进了前台，由本类写入。 */
    protected abstract var serviceInForeground: Boolean

    /** 当前通知的两行文字（字符串资源 id）。 */
    protected abstract fun notificationText(): Pair<Int, Int>

    /** 注册/注销调度状态监听；回调在主线程上发生。 */
    protected abstract fun registerHostListener(onChange: () -> Unit)
    protected abstract fun unregisterHostListener()

    /** 服务不是自己要退出却被销毁了，通知调度收尾。 */
    protected abstract fun onServiceDestroyed()

    /** 进不了前台，把原因报给调度。 */
    protected abstract fun onServiceStartFailed(message: String)

    override val channelId: String = CHANNEL_ID
    override val channelName: String get() = getString(R.string.notification_channel_name)
    override val notificationIcon: Int = R.drawable.ic_notification

    override fun notificationContent(): Pair<String, String> =
        notificationText().let { (title, text) -> getString(title) to getString(text) }

    override fun notificationIntent(): PendingIntent = AppIntents.openApp(this)

    override fun onForegroundStartFailed(e: RuntimeException) {
        onServiceStartFailed("${e.javaClass.simpleName}：${e.message}")
    }

    protected open fun logError(message: String, e: Throwable) = DiagLog.e(logTag, message, e)
    protected open fun logWarning(message: String) = DiagLog.w(logTag, message)

    private var inForeground = false
    private var lastStartId = 0
    private var leaving = false
    private var lastNotification: Pair<Int, Int>? = null

    override fun onCreate() {
        super.onCreate()
        registerHostListener { onControllerChanged() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        // 用 startForegroundService 起的服务必须尽快进前台，哪怕马上就要退出。
        if (!enterForeground()) return START_NOT_STICKY
        inForeground = true
        serviceInForeground = true
        lastNotification = notificationText()
        if (!wantsForeground) leave()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterHostListener()
        if (inForeground) serviceInForeground = false
        if (!leaving) onServiceDestroyed()
        super.onDestroy()
    }

    private fun onControllerChanged() {
        if (!wantsForeground) {
            leave()
            return
        }
        if (!inForeground) return
        val content = notificationText()
        if (content == lastNotification) return
        lastNotification = content
        updateNotification()
    }

    private fun leave() {
        if (leaving) return
        leaving = true
        if (inForeground) {
            leaveForeground()
            inForeground = false
            serviceInForeground = false
        }
        // 只在没有更新的启动请求时才真的停：调度刚放手又马上要求前台时，新的请求还排在后面。
        stopSelf(lastStartId)
    }

    protected companion object {
        /** 与有线、无线共用一个通知渠道（同一类通知）。 */
        const val CHANNEL_ID = "connection"
    }
}
