package com.lynkco.carlink.carlink

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.util.Log

/**
 * Plays silent loop from assets/empty.mp3 to claim/hold head-unit media audio focus
 * when ICCOA CarLink starts casting on Lynk&Co 820A.
 */
class EmptyMediaHelper(private val context: Context) {

    private var player: MediaPlayer? = null

    fun startSilentHold() {
        if (player != null) return
        try {
            val afd = context.assets.openFd("empty.mp3")
            val mp = MediaPlayer().apply {
                // AudioAttributes / MediaPlayer.setAudioAttributes 都是 API 21 才有的，
                // Android 4.x 上直接跳过（用默认 stream type 即可），否则 NoSuchMethodError。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                }
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                isLooping = true
                setVolume(0f, 0f)
                prepare()
                start()
            }
            afd.close()
            player = mp
            Log.i(TAG, "Silent media focus hold started")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start silent media hold: ${t.message}")
        }
    }

    fun stopSilentHold() {
        try {
            player?.stop()
            player?.release()
        } catch (_: Throwable) {
        } finally {
            player = null
        }
    }

    companion object {
        private const val TAG = "EmptyMediaHelper"
    }
}
