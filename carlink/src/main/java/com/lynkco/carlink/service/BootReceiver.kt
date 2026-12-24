package com.lynkco.carlink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.config.CarLinkPrefs

/**
 * 监听系统开机/解锁/覆盖安装广播：
 * - 支持 FBE Direct Boot (`LOCKED_BOOT_COMPLETED` 读取 DE 存储并记录日志，解锁后再拉起 CE 服务)
 * - 收到 `BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `USER_PRESENT` / `MY_PACKAGE_REPLACED` 时
 *   按 `autoStartOnBoot` 在后台静默拉起 `CarLinkForegroundService`（不强弹 Activity 抢桌面）
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        val userUnlocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            um?.isUserUnlocked ?: true
        } else {
            true
        }
        val autoStart = CarLinkPrefs.readAutoStartSafely(context)
        val msg = "BootReceiver onReceive action=$action userUnlocked=$userUnlocked autoStart=$autoStart"
        Log.i(TAG, msg)
        try {
            if (userUnlocked) {
                LynkcoCarLinkApp.app.carLinkManager.appendLog(msg)
            }
        } catch (_: Throwable) {
        }

        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            // Do not start CE-dependent foreground service before FBE unlock; wait for BOOT_COMPLETED / USER_PRESENT.
            return
        }

        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != ACTION_EAS_LAUNCH_BAT_3RD &&
            action != ACTION_QUICKBOOT_POWERON &&
            action != ACTION_HTC_QUICKBOOT_POWERON &&
            action != Intent.ACTION_USER_PRESENT &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        if (!userUnlocked) {
            Log.i(TAG, "User still locked on $action, deferring service start")
            return
        }

        if (!autoStart) {
            Log.i(TAG, "autoStartOnBoot is disabled, ignoring $action")
            return
        }

        try {
            CarLinkForegroundService.start(context)
            val okMsg = "CarLinkForegroundService started via $action"
            Log.i(TAG, okMsg)
            try {
                LynkcoCarLinkApp.app.carLinkManager.appendLog(okMsg)
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            val errMsg = "Failed to start CarLinkForegroundService via $action: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, errMsg, t)
            try {
                LynkcoCarLinkApp.app.carLinkManager.appendLog(errMsg)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "CarLink_BootReceiver"
        private const val ACTION_EAS_LAUNCH_BAT_3RD = "com.ecarx.intent.action.EAS_LAUNCH_BAT_3RD"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
