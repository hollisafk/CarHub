package com.lynkco.carlink.cluster

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display

/**
 * Finds and tracks Lynk&Co 820A instrument cluster secondary Display (displayId > 0).
 * Never returns the main center display (displayId == 0).
 */
class ClusterDisplayFinder(
    context: Context,
    private val onDisplayChanged: (Display?) -> Unit,
) {
    private val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = notifyCurrent()
        override fun onDisplayRemoved(displayId: Int) = notifyCurrent()
        override fun onDisplayChanged(displayId: Int) = notifyCurrent()
    }

    fun start() {
        if (listening) return
        listening = true
        dm.registerDisplayListener(listener, handler)
        notifyCurrent()
    }

    fun stop() {
        if (!listening) return
        listening = false
        dm.unregisterDisplayListener(listener)
    }

    fun findClusterDisplay(): Display? {
        val presentationDisplays = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        presentationDisplays.firstOrNull { it.displayId > 0 }?.let { return it }
        return dm.displays.firstOrNull { it.displayId > 0 }
    }

    private fun notifyCurrent() {
        onDisplayChanged(findClusterDisplay())
    }

    companion object {
        fun describe(display: Display?): String {
            if (display == null) return "未检测到仪表副屏"
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(m)
            val name = display.name?.trim().orEmpty().ifEmpty { "副屏" }
            return "$name · ID ${display.displayId} · ${m.widthPixels}×${m.heightPixels}"
        }
    }
}
