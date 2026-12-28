package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.BaseForegroundService
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R

/**
 * 有线投屏的前台服务：前台状态与通知走 [BaseForegroundService]，
 * 连接本身由 [ConnectionController] 调度。
 */
class ConnectionService : BaseForegroundService() {

    private val controller: ConnectionController get() = (application as OpenHcApp).connection
    private var hostListener: ConnectionController.HostListener? = null

    override val logTag = "OpenHC-Connection"
    override val notificationId = 1
    override val wantsForeground: Boolean get() = controller.wantsForeground
    override var serviceInForeground: Boolean
        get() = controller.serviceInForeground
        set(value) { controller.serviceInForeground = value }

    override fun notificationContent(): Pair<Int, Int> = when (controller.state.value.phase) {
        Phase.PROJECTING -> R.string.notification_projecting to R.string.notification_projecting_text
        Phase.PAIRING -> R.string.notification_connecting to R.string.notification_pairing_text
        Phase.CONFIRM_ON_PHONE, Phase.CONNECTING, Phase.WAITING_USB_PERMISSION, Phase.USB_DEBUGGING_ON ->
            R.string.notification_connecting to R.string.notification_connecting_text
        Phase.REPLUG_REQUIRED -> R.string.notification_waiting to R.string.notification_replug_text
        Phase.STOPPING -> R.string.notification_waiting to R.string.notification_stopping_text
        Phase.IDLE, Phase.PREPARING, Phase.WAITING_FOR_PHONE ->
            R.string.notification_waiting to R.string.notification_waiting_text
    }

    override fun registerHostListener(onChange: () -> Unit) {
        hostListener = ConnectionController.HostListener(onChange).also { controller.addHostListener(it) }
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
