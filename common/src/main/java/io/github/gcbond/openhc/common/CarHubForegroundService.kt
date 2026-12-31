package io.github.gcbond.openhc.common

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * 四端共用的前台服务骨架：只管通知渠道、通知构建、前台状态与 API 34 前台服务类型，
 * 连接调度由各自的 Controller / Manager 负责。
 *
 * 之前 HiCar 的两个服务继承 app 侧的 BaseForegroundService，CarLink 自建 NotificationChannel 与
 * PendingIntent，DiPlay 又用原生 Notification.Builder 画一份：三套语义相同、后台启动和通知权限
 * 的兼容口径却不一致。现在统一到本类，各端只提供渠道 id、图标、两行文字与点击跳转。
 */
abstract class CarHubForegroundService : Service() {

    /** 通知渠道 id，各端一个，互不覆盖。 */
    protected abstract val channelId: String

    /** 通知渠道名称（安卓 8.0 起建渠道用）。 */
    protected abstract val channelName: String

    /** 常驻通知 id，各端一个。 */
    protected abstract val notificationId: Int

    /** 状态栏小图标资源 id。 */
    protected abstract val notificationIcon: Int

    /** 通知两行文字。 */
    protected abstract fun notificationContent(): Pair<String, String>

    /** 点击通知要打开的页面。 */
    protected abstract fun notificationIntent(): PendingIntent

    /** 前台服务类型：四端都是蓝牙 / Wi-Fi / USB 直连，归 connectedDevice。 */
    protected open fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensureLow(this, channelId, channelName)
    }

    /** 进前台；返回 false 表示被系统拒绝（安卓 12 后台启动限制 / 安卓 14 前置条件不满足）。 */
    protected fun enterForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            notificationId,
            build(),
            foregroundType(),
        )
        true
    } catch (e: RuntimeException) {
        CarHubLog.w(
            CarHubLog.Endpoint.Common,
            "ForegroundService",
            "${javaClass.simpleName} 进不了前台：${e.javaClass.simpleName}：${e.message}",
            e,
        )
        onForegroundStartFailed(e)
        false
    }

    /** 通知两行文字变了就刷新；安卓 13 起没通知权限时服务照常运行。 */
    protected fun updateNotification() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                NotificationManagerCompat.from(this).notify(notificationId, build())
            } catch (e: SecurityException) {
                CarHubLog.w(CarHubLog.Endpoint.Common, "ForegroundService", "更新通知失败：${e.message}", e)
            }
        }
    }

    protected fun leaveForeground() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    protected open fun onForegroundStartFailed(e: RuntimeException) = Unit

    private fun build(): Notification = buildNotification(
        this,
        channelId,
        notificationIcon,
        notificationContent(),
        notificationIntent(),
    )

    companion object {

        /** 统一的常驻通知构建：四项语义（ongoing / onlyAlertOnce / showWhen / category）全端一致。 */
        fun buildNotification(
            context: Context,
            channelId: String,
            smallIcon: Int,
            content: Pair<String, String>,
            contentIntent: PendingIntent?,
        ): Notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(content.first)
            .setContentText(content.second)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        /** 点通知回应用：targetSdk 36 起必须显式声明可变性，只需要打开页面，用 FLAG_IMMUTABLE。 */
        fun contentIntent(context: Context, activity: Class<*>): PendingIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        /** 前台服务类型：安卓 14（API 34）起必须带类型，四端统一 connectedDevice。 */
        fun connectedDeviceType(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
    }
}
