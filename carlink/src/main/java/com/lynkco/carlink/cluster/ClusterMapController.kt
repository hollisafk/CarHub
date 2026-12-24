package com.lynkco.carlink.cluster

import android.app.Activity
import android.content.Context
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.carlink.MusicSnapshot
import com.lynkco.carlink.carlink.NaviSnapshot
import com.lynkco.carlink.config.CarLinkPrefs
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.ClusterTheme

/**
 * Android 5.1 legacy flavor: instrument-cluster projection is intentionally disabled.
 *
 * The original implementation depends on Lynk/EcarX DIM services, secondary displays,
 * overlay windows and Android 9 behavior. This no-op controller preserves the app's
 * public call sites while ensuring those vendor classes are never initialized.
 */
class ClusterMapController(
    @Suppress("unused") private val context: Context,
    @Suppress("unused") private val prefs: CarLinkPrefs,
    @Suppress("unused") private val carLinkManager: CarLinkManager,
) {
    fun bindHostActivity(activity: Activity?) = Unit

    fun startMonitoring() = Unit

    fun stopMonitoring() = Unit

    fun setMode(mode: ClusterMapMode) = Unit

    fun setTheme(theme: ClusterTheme) = Unit

    fun onPhoneMapForegroundChanged(isMapForeground: Boolean, appName: String) = Unit

    fun onNavigationStartedByTts() = Unit

    fun onNavigationUpdated(navi: NaviSnapshot) = Unit

    fun onClusterVideoRendering(videoWidth: Int, videoHeight: Int) = Unit

    fun onSecondaryStreamUnavailable() = Unit

    fun onSessionDisconnected() = Unit

    fun onMusicUpdated(music: MusicSnapshot) = Unit

    fun getLatestTelemetry(): ClusterTelemetryData = ClusterTelemetryData()

    fun enableClusterProjection(reason: String = "仪表功能已在 Android 5.1 兼容版中禁用") = Unit

    fun disableClusterProjection() = Unit

    fun resetDimLock() = Unit

    fun isProjectionActive(): Boolean = false

    fun updateClusterViewport(
        zoomPercent: Int = 116,
        offsetX: Int = 40,
        offsetY: Int = 20,
        vignetteEnabled: Boolean = false,
    ) = Unit

    fun resetClusterViewport() = Unit
}
