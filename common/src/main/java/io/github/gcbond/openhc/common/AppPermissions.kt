package io.github.gcbond.openhc.common

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 两个接收端共用的运行时权限工具。
 *
 * 安卓 6.0（API 23）以前没有运行时权限，权限安装即授予；`checkSelfPermission` 和
 * `requestPermissions` 这两个方法本身也是 23 才有的，低版本直接调会 `NoSuchMethodError`。
 * OpenHC 原来的 `compat.Compat` 和 DiPlay 的 `MainActivity` 各写了一份同样的判断，
 * 合并后统一走这里，两边只保留调用。
 */
object AppPermissions {

    /** 这个权限现在是不是有效（23 以下一律视为已授予）。 */
    fun isGranted(context: Context, permission: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /** 过滤出还没授予的权限；顺序保持不变。 */
    fun missing(context: Context, permissions: Collection<String>): List<String> =
        permissions.filterNot { isGranted(context, it) }

    /**
     * 申请还没授予的权限。
     *
     * @return 是否真的发起了申请（全都已有、或系统低于 6.0 时返回 false）。
     */
    fun request(activity: Activity, permissions: Collection<String>, requestCode: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val lacking = missing(activity, permissions)
        if (lacking.isEmpty()) return false
        @Suppress("DEPRECATION")
        activity.requestPermissions(lacking.toTypedArray(), requestCode)
        return true
    }

    /** 用户是不是明确拒绝过（勾了「不再询问」）。低版本没有这个概念，返回 false。 */
    fun shouldShowRationale(activity: Activity, permission: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            activity.shouldShowRequestPermissionRationale(permission)
        } else {
            false
        }
}
