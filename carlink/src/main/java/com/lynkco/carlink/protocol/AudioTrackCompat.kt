package com.lynkco.carlink.protocol

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build

internal object AudioTrackCompat {

    fun create(
        attributes: AudioAttributes?,
        legacyStreamType: Int,
        sampleRate: Int,
        channelMask: Int,
        bufferSizeInBytes: Int,
    ): AudioTrack {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && attributes != null) {
            Api23AudioTrack.create(
                attributes = attributes,
                sampleRate = sampleRate,
                channelMask = channelMask,
                bufferSizeInBytes = bufferSizeInBytes,
            )
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                legacyStreamType,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeInBytes,
                AudioTrack.MODE_STREAM,
            )
        }
    }
}

@TargetApi(Build.VERSION_CODES.M)
private object Api23AudioTrack {

    fun create(
        attributes: AudioAttributes,
        sampleRate: Int,
        channelMask: Int,
        bufferSizeInBytes: Int,
    ): AudioTrack {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeInBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}
