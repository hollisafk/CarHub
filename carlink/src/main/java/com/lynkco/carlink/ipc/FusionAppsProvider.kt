package com.lynkco.carlink.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.carlink.LinkPhase
import com.lynkco.carlink.protocol.IccoaProto
import java.io.File
import java.io.FileNotFoundException

/**
 * Cross-process bridge exposing live ICCOA 2.0/3.0 Fusion Desktop apps, PNG icons,
 * and connection state to the native Lynk&Co OEM enhanced launcher (`ecarx.launcher3`).
 */
class FusionAppsProvider : ContentProvider() {

    /**
     * authority 不再写死为上游的 `com.lynkco.carlink.fusion`：合并包（`com.carhub.link`）和上游
     * 独立 LynkcoCarLink（`com.lynkco.carlink`）如果同时装着，两个 APK 声明同一个 authority 会被
     * 系统以 `INSTALL_FAILED_CONFLICTING_PROVIDER` 拒绝安装（表现为“已被占用”）。
     * 这里改为按 applicationId 派生，两边就能共存。
     */
    private var authority: String = ""

    private val matcher = UriMatcher(UriMatcher.NO_MATCH)

    override fun onCreate(): Boolean {
        authority = context?.packageName ?: DEFAULT_PACKAGE
        matcher.addURI(authority, "state", CODE_STATE)
        matcher.addURI(authority, "apps", CODE_APPS)
        matcher.addURI(authority, "icon/#", CODE_ICON)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val mgr = runCatching { LynkcoCarLinkApp.app.carLinkManager }.getOrNull() ?: return null
        val prefs = runCatching { LynkcoCarLinkApp.app.prefs }.getOrNull()
        return when (matcher.match(uri)) {
            CODE_STATE -> {
                val st = mgr.state
                val connected = st.phase == LinkPhase.CONNECTED || st.phase == LinkPhase.CASTING
                val apps = mgr.fusionApps
                val callerPkg = callingPackage
                val allowPin = callerPkg == null ||
                    callerPkg == context?.packageName ||
                    callerPkg == "ecarx.launcher3"
                MatrixCursor(
                    arrayOf("connected", "device_name", "phase", "pin_code", "vivo_mode", "app_count", "navigating")
                ).apply {
                    addRow(
                        arrayOf(
                            if (connected) 1 else 0,
                            st.deviceName.ifBlank { prefs?.carName ?: "Lynk&Co 820A" },
                            st.phase.name,
                            if (allowPin) st.pinCode else "",
                            prefs?.vivoDesktopMode?.name ?: "CAR_LAUNCHER_NAVI_CARD",
                            apps.size,
                            if (st.navi.navigating) 1 else 0,
                        )
                    )
                }
            }
            CODE_APPS -> {
                val apps = mgr.fusionApps
                MatrixCursor(
                    arrayOf("app_id", "label", "package_name", "category", "has_icon")
                ).apply {
                    for (app in apps) {
                        val iconFile = iconFileFor(context, app.appId)
                        val hasIcon = (app.iconBytes != null && app.iconBytes.isNotEmpty()) ||
                            (iconFile != null && iconFile.isFile && iconFile.length() > 0)
                        addRow(
                            arrayOf(
                                app.appId,
                                app.label,
                                app.packageName,
                                app.category,
                                if (hasIcon) 1 else 0,
                            )
                        )
                    }
                }
            }
            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (matcher.match(uri) != CODE_ICON) {
            throw FileNotFoundException("Unsupported URI: $uri")
        }
        val appId = uri.lastPathSegment?.toIntOrNull()
            ?: throw FileNotFoundException("Invalid appId in URI: $uri")
        val ctx = context ?: throw FileNotFoundException("No context")
        val file = iconFileFor(ctx, appId)
            ?: throw FileNotFoundException("No cache dir")
        if (!file.isFile || file.length() == 0L) {
            val mgr = runCatching { LynkcoCarLinkApp.app.carLinkManager }.getOrNull()
            val bytes = mgr?.fusionApps?.firstOrNull { it.appId == appId }?.iconBytes
            if (bytes != null && bytes.isNotEmpty()) {
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
            } else {
                throw FileNotFoundException("Icon not cached for appId=$appId")
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when (matcher.match(uri)) {
        CODE_STATE -> "vnd.android.cursor.item/vnd.lynkco.carlink.state"
        CODE_APPS -> "vnd.android.cursor.dir/vnd.lynkco.carlink.app"
        CODE_ICON -> "image/png"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val DEFAULT_PACKAGE = "com.carhub.link"
        private const val AUTHORITY_SUFFIX = ".carlink.fusion"

        /** 与清单里的 `${applicationId}.carlink.fusion` 保持一致的运行时派生值。 */
        internal fun authorityOf(context: Context): String = context.packageName + AUTHORITY_SUFFIX

        fun stateUri(context: Context): Uri = Uri.parse("content://${authorityOf(context)}/state")
        fun appsUri(context: Context): Uri = Uri.parse("content://${authorityOf(context)}/apps")

        const val ACTION_FUSION_STATE_CHANGED = "com.lynkco.carlink.ACTION_FUSION_STATE_CHANGED"
        const val ACTION_LAUNCH_FUSION_APP = "com.lynkco.carlink.ACTION_LAUNCH_FUSION_APP"
        const val EXTRA_APP_ID = "extra_app_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_LABEL = "extra_label"

        private const val CODE_STATE = 1
        private const val CODE_APPS = 2
        private const val CODE_ICON = 3

        fun cacheIcons(context: Context, apps: List<IccoaProto.PhoneAppInfo>) {
            val dir = File(context.cacheDir, "fusion_icons").apply { mkdirs() }
            for (app in apps) {
                val bytes = app.iconBytes ?: continue
                if (bytes.isEmpty()) continue
                runCatching {
                    val f = File(dir, "${app.appId}.png")
                    if (!f.isFile || f.length() != bytes.size.toLong()) {
                        f.writeBytes(bytes)
                    }
                }
            }
        }

        fun notifyUpdated(context: Context, connected: Boolean, appCount: Int) {
            runCatching {
                context.contentResolver.notifyChange(stateUri(context), null)
                context.contentResolver.notifyChange(appsUri(context), null)
            }
            val intent = Intent(ACTION_FUSION_STATE_CHANGED).apply {
                putExtra("connected", connected)
                putExtra("app_count", appCount)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            runCatching { context.sendBroadcast(intent) }
            // Also target OEM enhanced launcher directly for Android 8+ implicit broadcast rules
            runCatching {
                context.sendBroadcast(Intent(intent).setPackage("ecarx.launcher3"))
            }
        }

        private fun iconFileFor(context: Context?, appId: Int): File? {
            val ctx = context ?: return null
            return File(File(ctx.cacheDir, "fusion_icons"), "$appId.png")
        }
    }
}
