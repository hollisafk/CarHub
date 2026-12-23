package io.github.gcbond.openhc.common

import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * 两个接收端共用的前台服务通知渠道。
 *
 * 安卓 8.0（API 26）起没有渠道的通知发不出去；OpenHC 的 ConnectionService / WirelessService
 * 用 androidx 的 NotificationChannelCompat 写了两遍，DiPlay 的 LiteSessionService 又用原生 API
 * 写了一遍，三处语义相同。合并后统一走这里，各自只保留自己的渠道 id 和名称。
 */
object NotificationChannels {

    /** 建一个低优先级的常驻通知渠道；已存在时什么都不做。26 以下直接返回。 */
    fun ensureLow(context: Context, id: String, name: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(id) != null) return
        val channel = android.app.NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW)
        // 前台服务通知不需要角标，和合并前两个接收端的行为保持一致。
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }
}
