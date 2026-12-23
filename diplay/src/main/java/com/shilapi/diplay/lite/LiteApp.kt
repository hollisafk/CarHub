package com.shilapi.diplay.lite

import android.app.Application
import android.content.Context
import android.os.Environment
import android.util.Log
import com.shilapi.xcertplay.diag.CarPlayStageLog
import com.shilapi.xcertplay.diag.boundedTrace
import com.shilapi.xcertplay.network.NetworkFamilyGuard
import java.io.File

/**
 * DiPlay Lite 的进程级初始化。
 *
 * 合并进 OpenHC 后整个 APK 只有一个 Application（io.github.gcbond.openhc.MergedApp），
 * 它不能同时是 OpenHcApp 和 LiteApp，所以把原来 LiteApp.onCreate 里的逻辑原样搬到这里，
 * 由 MergedApp 调用。保留 LiteApp 只是为了让单独编译 DiPlay 模块时还能跑。
 */
object LiteRuntime {

    @Volatile
    private var initialized = false

    fun initialize(app: Application) {
        if (initialized) return
        initialized = true

        // 合并版：读取三处界面共用的深/浅色偏好，DiPlay 的 Ui 色值都是 get() 属性，这里读完就生效。
        io.github.gcbond.openhc.common.ThemePrefs.load(app)

        // 外置蓝牙 dongle 在合并包里被两套栈共用，这里把「CarPlay 这侧怎么真停掉」注册给租约，
        // 由 [io.github.gcbond.openhc.common.UsbDongleLease] 在 HiCar 接手时调用。
        io.github.gcbond.openhc.common.UsbDongleLease.register(
            io.github.gcbond.openhc.common.UsbDongleLease.CARPLAY,
        ) {
            com.shilapi.xcertplay.usbbt.UsbBtStandby.stop()
        }

        val directory = logDirectory(app)

        val previousVerdict = LiteLog.classifyPreviousSession(directory)
        LiteLog.attachFileLog(directory)

        CarPlayStageLog.install { stage, detail -> LiteLog.stage(stage, detail) }

        CarPlayStageLog.installFailure { stage, failureClass, detail ->
            LiteLog.failure(stage, failureClass, detail)
        }

        CarPlayStageLog.installCredential(
            credential = { beforeTcp -> LiteLog.credentialIssued(beforeTcp) },
            tcpAccepted = { LiteLog.airPlayTcpAccepted() },

            noAuth = { LiteLog.credentialNoAuth() },
        )
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->

            try {
                LiteLog.log(
                    "crash",
                    "线程 $thread 未捕获异常：${throwable.boundedTrace(maxFrames = 12)}",
                )
            } catch (_: Throwable) {
            }

            LiteLog.flushNow()
            previous?.uncaughtException(thread, throwable)
        }

        DeviceCode.initialize(app)
        LiteLog.log(
            "app",
            "DiPlay Lite 进程启动 versionName=${app.packageManager.getPackageInfo(app.packageName, 0).versionName}",
        )

        LiteLog.log("app", "设备码 ${DeviceCode.describe()}")

        LiteLog.log("app", "网络族自检 ${NetworkFamilyGuard.selfCheckAtStartup().describe()}")

        LiteLog.log("app", "上会话判决：${LiteLog.verdictLabel(previousVerdict)}（$previousVerdict）")
    }

    private fun logDirectory(context: Context): File {
        @Suppress("DEPRECATION")
        val external = Environment.getExternalStorageDirectory()
        if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            val dir = File(external, "DiPlayLite")
            if (dir.mkdirs() || dir.isDirectory) return dir
        }
        val fallback = context.getExternalFilesDir(null) ?: File(context.filesDir, "logs")

        Log.w(
            "LiteApp",
            "外部存储不可用 state=${Environment.getExternalStorageState()}，" +
                "日志降级到 ${fallback.absolutePath}",
        )
        return fallback
    }
}

/**
 * 单独编译/安装 DiPlay 模块时仍然可用的 Application（合并包里不会用到）。
 */
class LiteApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LiteRuntime.initialize(this)
    }
}
