package com.lynkco.carlink.protocol

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Isolated so Android 5.1's runtime/verifier does not need to resolve
 * [AudioFocusRequest] while loading the legacy audio path.
 */
@TargetApi(Build.VERSION_CODES.O)
internal object Api26AudioFocus {

    fun request(
        audioManager: AudioManager,
        attributes: AudioAttributes,
        gain: Int,
        listener: AudioManager.OnAudioFocusChangeListener,
    ): AudioFocusRequestResult {
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(listener)
            .build()
        val result = audioManager.requestAudioFocus(request)
        return AudioFocusRequestResult(result, AudioFocusToken(listener, request))
    }

    fun abandon(audioManager: AudioManager, request: Any): Int {
        return audioManager.abandonAudioFocusRequest(request as AudioFocusRequest)
    }
}
