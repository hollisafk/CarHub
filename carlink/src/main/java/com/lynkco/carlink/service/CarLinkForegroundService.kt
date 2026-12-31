package com.lynkco.carlink.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.ui.MainActivity
import io.github.gcbond.openhc.common.CarHubForegroundService

/**
 * CarLink 前台服务：通知渠道、PendingIntent 与前台类型统一走 [CarHubForegroundService]，
 * 这里只管唤醒接收器与 CarLink 栈的启停。
 */
class CarLinkForegroundService : CarHubForegroundService() {

    override val channelId: String = CHANNEL_ID
    override val channelName: String = "Lynk&Co CarLink 服务"
    override val notificationId: Int = NOTIF_ID
    override val notificationIcon: Int = android.R.drawable.stat_sys_data_bluetooth

    override fun notificationContent(): Pair<String, String> =
        "Lynk&Co CarLink 运行中" to "无线互联与仪表地图投屏服务已就绪"

    override fun notificationIntent(): PendingIntent =
        CarHubForegroundService.contentIntent(this, MainActivity::class.java)

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val app = LynkcoCarLinkApp.app
            app.carLinkManager.appendLog("CarLinkForegroundService wake event ($action) -> ensuring stack alive")
            app.clusterController.startMonitoring()
            app.carLinkManager.ensureStarted()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!enterForeground()) {
            stopSelf()
            return
        }
        val app = LynkcoCarLinkApp.app
        app.clusterController.startMonitoring()
        app.carLinkManager.ensureStarted()
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(wakeReceiver, filter)
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(wakeReceiver)
        } catch (_: Throwable) {
        }
        val app = LynkcoCarLinkApp.app
        app.clusterController.stopMonitoring()
        app.carLinkManager.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "lynkco_carlink_service"
        private const val NOTIF_ID = 8201

        fun start(context: Context) {
            val intent = Intent(context, CarLinkForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
