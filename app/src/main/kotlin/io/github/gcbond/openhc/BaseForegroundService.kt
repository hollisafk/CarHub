package io.github.gcbond.openhc

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.platform.compat.DiagLog

/**
 * 有线/无线投屏共用的前台服务骨架：只管前台状态、通知创建与更新、退出与错误上报，
 * 连接调度由各自的 Controller 负责。两个子类只需提供控制器适配和通知两行文字。
 *
 * 类型是 connectedDevice（安卓 14 起必须声明类型，并要求满足运行时前置条件之一；
 * 本应用靠清单里的 CHANGE_NETWORK_STATE 满足）。
 */
abstract class BaseForegroundService : Service() {

    /** 日志标签。 */
    protected abstract val logTag: String

    /** 通知 id：有线和无线各自一个，共用同一个通知渠道。 */
    protected abstract val notificationId: Int

    /** 调度是否要求留在前台。 */
    protected abstract val wantsForeground: Boolean

    /** 服务是否真的进了前台，由本类写入。 */
    protected abstract var serviceInForeground: Boolean

    /** 当前通知的两行文字（字符串资源 id）。 */
    protected abstract fun notificationContent(): Pair<Int, Int>

    /** 注册/注销调度状态监听；回调在主线程上发生。 */
    protected abstract fun registerHostListener(onChange: () -> Unit)
    protected abstract fun unregisterHostListener()

    /** 服务不是自己要退出却被销毁了，通知调度收尾。 */
    protected abstract fun onServiceDestroyed()

    /** 进不了前台，把原因报给调度。 */
    protected abstract fun onServiceStartFailed(message: String)

    protected open fun logError(message: String, e: Throwable) = DiagLog.e(logTag, message, e)
    protected open fun logWarning(message: String) = DiagLog.w(logTag, message)

    private var inForeground = false
    private var lastStartId = 0
    private var leaving = false
    private var lastNotification: Pair<Int, Int>? = null

    override fun onCreate() {
        super.onCreate()
        registerHostListener { onControllerChanged() }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        // 用 startForegroundService 起的服务必须尽快进前台，哪怕马上就要退出。
        if (!enterForeground()) return START_NOT_STICKY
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

    private fun enterForeground(): Boolean {
        val content = notificationContent()
        return try {
            ServiceCompat.startForeground(this, notificationId, build(content), foregroundType())
            inForeground = true
            serviceInForeground = true
            lastNotification = content
            true
        } catch (e: RuntimeException) {
            // 安卓 12 起后台启动被拒（ForegroundServiceStartNotAllowedException）、安卓 14 起前置条件不满足（SecurityException）。
            logError("进不了前台", e)
            onServiceStartFailed("${e.javaClass.simpleName}：${e.message}")
            leaving = true
            stopSelf(lastStartId)
            false
        }
    }

    private fun onControllerChanged() {
        if (!wantsForeground) {
            leave()
            return
        }
        if (!inForeground) return
        val content = notificationContent()
        if (content == lastNotification) return
        lastNotification = content
        // 安卓 13 起没有通知权限时通知不显示，前台服务照常运行。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                NotificationManagerCompat.from(this).notify(notificationId, build(content))
            } catch (e: SecurityException) {
                logWarning("更新通知失败：${e.message}")
            }
        }
    }

    private fun leave() {
        if (leaving) return
        leaving = true
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
            serviceInForeground = false
        }
        // 只在没有更新的启动请求时才真的停：调度刚放手又马上要求前台时，新的请求还排在后面。
        stopSelf(lastStartId)
    }

    private fun createChannel() {
        // 渠道创建统一走公共模块（DiPlay 侧也用同一份），这里只给 id 和名称。
        io.github.gcbond.openhc.common.NotificationChannels.ensureLow(
            this,
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
        )
    }

    private fun build(content: Pair<Int, Int>): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(content.first))
            .setContentText(getString(content.second))
            .setContentIntent(AppIntents.openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    protected companion object {
        /** 与有线、无线共用一个通知渠道（同一类通知）。 */
        const val CHANNEL_ID = "connection"
    }
}
