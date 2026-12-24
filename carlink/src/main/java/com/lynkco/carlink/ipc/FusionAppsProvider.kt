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

    private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(AUTHORITY, "state", CODE_STATE)
        addURI(AUTHORITY, "apps", CODE_APPS)
        addURI(AUTHORITY, "icon/#", CODE_ICON)
    }

    override fun onCreate(): Boolean = true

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
        const val AUTHORITY = "com.lynkco.carlink.fusion"
        val URI_STATE: Uri = Uri.parse("content://$AUTHORITY/state")
        val URI_APPS: Uri = Uri.parse("content://$AUTHORITY/apps")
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
                context.contentResolver.notifyChange(URI_STATE, null)
                context.contentResolver.notifyChange(URI_APPS, null)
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
