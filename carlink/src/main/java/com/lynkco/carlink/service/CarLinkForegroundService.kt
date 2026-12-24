package com.lynkco.carlink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.ui.MainActivity

class CarLinkForegroundService : Service() {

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
        // 合并包的 targetSdk 是 36：安卓 14 起前台服务必须带类型，否则 startForeground 直接抛
        // MissingForegroundServiceTypeException。这台服务干的是蓝牙 + Wi-Fi 直连，归 connectedDevice，
        // 清单里也写了 android:foregroundServiceType="connectedDevice"。低版本仍用两参重载。
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIF_ID, notification)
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

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Lynk&Co CarLink 服务",
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(ch)
        }
        // 合并包的 targetSdk 是 36，安卓 12 起建 PendingIntent 必须显式声明可变性，否则服务一建就崩。
        // 这个通知只是「点回本应用」，不需要可变，用 FLAG_IMMUTABLE（安卓 6.0 起才有该常量）。
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            flags,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Lynk&Co CarLink 运行中")
            .setContentText("无线互联与仪表地图投屏服务已就绪")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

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
