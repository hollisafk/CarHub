package io.github.gcbond.openhc.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.gcbond.openhc.common.CarHubLog
import java.io.File

/**
 * 把校验通过的更新包交给系统安装器。
 *
 * 安装器由系统弹窗确认，应用只负责把文件以正确的方式交出去：
 * - API 24+ 用 FileProvider 的 `content://`（direct boot 之后系统禁止 `file://` 跨应用授权）；
 * - API 16–23 直接用 `file://`；
 * - API 26+ 先看有没有「安装未知应用」权限，没有就跳到本应用的授权页并给出提示。
 */
internal object UpdateInstaller {

    private const val MIME_APK = "application/vnd.android.package-archive"
    private const val TAG = "CarHubUpdate"

    /**
     * 拉起系统安装器；成功返回空串，失败返回给用户看的提示。
     * [activity] 为空时用 Application Context 并加 FLAG_ACTIVITY_NEW_TASK（后台下载完成后自动拉起）。
     */
    fun install(context: Context, apk: File, activity: Activity? = null): String {
        if (!apk.isFile) return "安装包已不存在，请重新下载"
        if (Build.VERSION.SDK_INT >= 26 && !canRequestPackageInstalls(context)) {
            return guideUnknownSources(context, apk, activity)
        }
        val uri: Uri = try {
            if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(context, "${context.packageName}.logfiles", apk)
            } else {
                @Suppress("DEPRECATION")
                Uri.fromFile(apk)
            }
        } catch (e: Exception) {
            CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "生成安装包 URI 失败：${e.javaClass.simpleName}: ${e.message}")
            return "安装失败：无法读取安装包文件（${e.javaClass.simpleName}）"
        }

        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME_APK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (tryStart(context, activity, view)) return ""

        val legacy = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, MIME_APK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (tryStart(context, activity, legacy)) return ""

        CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "未找到系统安装器：${apk.absolutePath}")
        return "未找到系统安装器，请用文件管理器手动安装：${apk.absolutePath}"
    }

    private fun canRequestPackageInstalls(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 26) context.packageManager.canRequestPackageInstalls() else true
    } catch (e: Exception) {
        false
    }

    private fun guideUnknownSources(context: Context, apk: File, activity: Activity?): String {
        if (Build.VERSION.SDK_INT >= 26) {
            val perApp = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
            if (tryStart(context, activity, perApp)) {
                return "请先允许「本应用安装未知应用」，再回来点「安装」。安装包已保存：${apk.absolutePath}"
            }
        }
        if (tryStart(context, activity, Intent(Settings.ACTION_SECURITY_SETTINGS))) {
            return "请在系统设置中开启「未知来源」，再回来点「安装」。安装包已保存：${apk.absolutePath}"
        }
        return "请在系统设置里允许安装未知应用，再用文件管理器安装：${apk.absolutePath}"
    }

    private fun tryStart(context: Context, activity: Activity?, intent: Intent): Boolean = try {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: Exception) {
        false
    }
}
