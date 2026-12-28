package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.BaseForegroundService
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.settings.AppLog

/**
 * 无线投屏的前台服务：前台状态与通知走 [BaseForegroundService]，
 * 连接本身由 [WirelessController] 调度。
 */
class WirelessService : BaseForegroundService() {

    private val controller: WirelessController get() = (application as OpenHcApp).wireless
    private var hostListener: WirelessController.HostListener? = null

    override val logTag = "OpenHC-Wireless"
    override val notificationId = 2
    override val wantsForeground: Boolean get() = controller.wantsForeground
    override var serviceInForeground: Boolean
        get() = controller.serviceInForeground
        set(value) { controller.serviceInForeground = value }

    override fun logError(message: String, e: Throwable) = AppLog.e(logTag, message, e)
    override fun logWarning(message: String) = AppLog.w(logTag, message)

    override fun notificationContent(): Pair<Int, Int> {
        val state = controller.state.value
        val autoRetry = controller.autoRetryPending
        return when (state.phase) {
            WirelessPhase.PROJECTING -> R.string.notification_projecting to R.string.notification_projecting_text
            WirelessPhase.CONNECTING -> R.string.wireless_notification_connecting to R.string.notification_connecting_text
            WirelessPhase.STOPPING -> R.string.wireless_notification_waiting to R.string.notification_stopping_text
            WirelessPhase.IDLE, WirelessPhase.PREPARING, WirelessPhase.WAITING_FOR_SCAN ->
                if (state.autoReconnect || autoRetry) {
                    R.string.wireless_notification_waiting to R.string.wireless_auto_notification_text
                } else {
                    R.string.wireless_notification_waiting to R.string.wireless_notification_scan_text
                }
        }
    }

    override fun registerHostListener(onChange: () -> Unit) {
        hostListener = WirelessController.HostListener(onChange).also { controller.addHostListener(it) }
    }

    override fun unregisterHostListener() {
        hostListener?.let { controller.removeHostListener(it) }
        hostListener = null
    }

    override fun onServiceDestroyed() {
        controller.onServiceDestroyed()
    }

    override fun onServiceStartFailed(message: String) {
        controller.onServiceStartFailed(message)
    }
}
