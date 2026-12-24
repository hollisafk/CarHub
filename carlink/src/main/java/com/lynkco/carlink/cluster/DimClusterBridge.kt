package com.lynkco.carlink.cluster

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Bridges Lynk&Co 820A instrument cluster projection mode via reflection.
 *
 * Matches factory ecarx.naviservice (NaviDashboardManager.setPresentationToDim):
 *   DimInteraction.create(context).setPresentationToDimSwitch(1, pkg, pkg, on)
 *
 * Uses pure reflection so the APK runs cleanly on both real 820A head units (with
 * framework ecarx.adapterapi) and stripped environments without NoClassDefFoundError.
 */
class DimClusterBridge(private val context: Context) {

    private var dimInteractionObj: Any? = null
    private var initAttempted = false

    @Volatile
    var dimProjectionActive: Boolean = false
        private set

    fun ensureInit(): Boolean {
        if (initAttempted) return dimInteractionObj != null
        initAttempted = true
        return try {
            val cls = Class.forName("com.ecarx.xui.adaptapi.diminteraction.DimInteraction")
            val createMethod = cls.getMethod("create", Context::class.java)
            val dim = createMethod.invoke(null, context.applicationContext)
            if (dim != null) {
                // DimInteraction lazily creates its internal mNaviInteraction inside getNaviInteraction();
                // calling setPresentationToDimSwitch() before getNaviInteraction() throws NPE in ecarx.adapterapi.
                try {
                    cls.getMethod("getNaviInteraction").invoke(dim)
                } catch (_: Throwable) {
                }
            }
            dimInteractionObj = dim
            Log.i(TAG, "DimInteraction.create() -> ${if (dimInteractionObj != null) "OK" else "null"}")
            dimInteractionObj != null
        } catch (t: Throwable) {
            val c = t.cause ?: t
            Log.w(TAG, "DimInteraction unavailable on this host: ${c.javaClass.simpleName}: ${c.message}")
            false
        }
    }

    /**
     * Requests the Lynk&Co 820A instrument cluster to enter or exit Presentation projection mode.
     */
    fun setClusterProjectionMode(enable: Boolean, sendAmapCompatBroadcast: Boolean): String {
        val results = ArrayList<String>()
        ensureInit()

        val dim = dimInteractionObj
        if (dim != null) {
            try {
                // Identical to factory NaviDashboardManager.setPresentationToDim():
                // setPresentationToDimSwitch(int type, String appPkg, String extPkg, boolean on)
                val method = dim.javaClass.getMethod(
                    "setPresentationToDimSwitch",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                method.invoke(dim, 1, AMAP_COMPAT_PKG, AMAP_COMPAT_PKG, enable)
                dimProjectionActive = enable
                results += "DimInteraction.setPresentationToDimSwitch($enable)=OK"
                Log.i(TAG, "setPresentationToDimSwitch(1, $AMAP_COMPAT_PKG, $enable) OK")
            } catch (t: Throwable) {
                results += "DimInteraction err=${t.javaClass.simpleName}"
                Log.w(TAG, "setPresentationToDimSwitch failed: ${t.message}")
            }
        } else {
            results += "DimInteraction=unavailable"
        }

        if (sendAmapCompatBroadcast) {
            try {
                val intent = Intent(ACTION_AMAP_BROADCAST_SEND).apply {
                    putExtra("KEY_TYPE", KEY_TYPE_GUIDE_STATE)
                    putExtra("EXTRA_STATE", if (enable) STATE_FIRST_FRAME_READY else STATE_EXIT_NAVI)
                    putExtra("EXTRA_PACKAGE", context.packageName)
                }
                context.sendBroadcast(intent)
                results += "AMapFirstFrameBroadcast($enable)=SENT"
                Log.i(TAG, "Sent AMap first-frame compat broadcast enable=$enable")
            } catch (t: Throwable) {
                results += "Broadcast err=${t.javaClass.simpleName}"
            }
        }

        if (dim == null && sendAmapCompatBroadcast) {
            dimProjectionActive = enable
        }
        return results.joinToString(" | ")
    }

    /**
     * One-shot recovery to release any stale DIM presentation/full-navi lock and return the
     * instrument cluster to normal mode.
     */
    fun resetStuckDimLock(): String {
        val results = ArrayList<String>()
        ensureInit()
        val dim = dimInteractionObj
        if (dim != null) {
            try {
                val dimCls = Class.forName("com.ecarx.xui.adaptapi.diminteraction.DimInteraction")
                val sw = dimCls.getMethod(
                    "setPresentationToDimSwitch",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                sw.invoke(dim, 1, AMAP_COMPAT_PKG, AMAP_COMPAT_PKG, false)
                results += "setPresentationToDimSwitch(false)=OK"
            } catch (t: Throwable) {
                val c = t.cause ?: t
                results += "switchFalse err=${c.javaClass.simpleName}:${c.message}"
            }
            try {
                val dimCls = Class.forName("com.ecarx.xui.adaptapi.diminteraction.DimInteraction")
                val menu = dimCls.getMethod("getDimMenuInteraction").invoke(dim)
                if (menu != null) {
                    val iface = Class.forName("com.ecarx.xui.adaptapi.diminteraction.IDimMenuInteraction")
                    val r = iface.getMethod("switchNaviMode", Int::class.javaPrimitiveType).invoke(menu, 1)
                    results += "switchNaviMode(1)=$r"
                }
            } catch (t: Throwable) {
                results += "naviMode1 err=${t.javaClass.simpleName}"
            }
        } else {
            results += "DimInteraction=unavailable"
        }
        try {
            val intent = Intent(ACTION_AMAP_BROADCAST_SEND).apply {
                putExtra("KEY_TYPE", KEY_TYPE_GUIDE_STATE)
                putExtra("EXTRA_STATE", STATE_EXIT_NAVI)
                putExtra("EXTRA_PACKAGE", context.packageName)
            }
            context.sendBroadcast(intent)
            results += "EXIT_NAVI=SENT"
        } catch (_: Throwable) {
        }
        dimProjectionActive = false
        val summary = results.joinToString(" | ")
        Log.i(TAG, "resetStuckDimLock -> $summary")
        return summary
    }

    companion object {
        private const val TAG = "DimClusterBridge"
        private const val AMAP_COMPAT_PKG = "com.autonavi.amapauto"
        private const val ACTION_AMAP_BROADCAST_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private const val KEY_TYPE_GUIDE_STATE = 10019
        private const val STATE_FIRST_FRAME_READY = 8
        private const val STATE_EXIT_NAVI = 9
    }
}
