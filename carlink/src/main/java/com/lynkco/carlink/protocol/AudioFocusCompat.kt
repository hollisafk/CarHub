package com.lynkco.carlink.protocol

import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build

/**
 * Opaque audio-focus ownership token. On API 26+ [request] holds an
 * [android.media.AudioFocusRequest]; on API 22-25 only the legacy listener is needed.
 */
internal class AudioFocusToken(
    val listener: AudioManager.OnAudioFocusChangeListener,
    val request: Any? = null,
)

internal data class AudioFocusRequestResult(
    val result: Int,
    val token: AudioFocusToken,
)

internal object AudioFocusCompat {

    fun request(
        audioManager: AudioManager,
        attributes: AudioAttributes?,
        legacyStreamType: Int,
        gain: Int,
        onFocusChange: (Int) -> Unit,
    ): AudioFocusRequestResult {
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            onFocusChange(change)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && attributes != null) {
            Api26AudioFocus.request(audioManager, attributes, gain, listener)
        } else {
            @Suppress("DEPRECATION")
            val result = audioManager.requestAudioFocus(listener, legacyStreamType, gain)
            AudioFocusRequestResult(result, AudioFocusToken(listener))
        }
    }

    fun abandon(audioManager: AudioManager, token: AudioFocusToken): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && token.request != null) {
            Api26AudioFocus.abandon(audioManager, token.request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(token.listener)
        }
    }
}
