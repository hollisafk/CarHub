package com.lynkco.carlink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import com.lynkco.carlink.LynkcoCarLinkApp

/**
 * Forwards steering-wheel media keys to ICCOA 2.0 ControlChannel (CustomKeyEvent).
 */
class MediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_MEDIA_BUTTON != intent.action) return
        @Suppress("DEPRECATION")
        val ev = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (ev.action != KeyEvent.ACTION_UP) return

        // Standard ICCOA CustomKeyEvent key codes from ucar.proto
        val code = when (ev.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> 0x0057
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 0x0058
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> 0x0055
            else -> return
        }
        LynkcoCarLinkApp.app.carLinkManager.sendMediaKeyCode(code)
    }
}
