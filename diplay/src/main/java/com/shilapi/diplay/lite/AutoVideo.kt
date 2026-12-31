package com.shilapi.diplay.lite

import android.annotation.TargetApi
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import io.github.gcbond.openhc.common.CarHubPrefs

/**
 * 参考 CarUp 的自动画面适配（AutoVideo / VideoPolicy）。
 *
 * 车机屏幕参数不一定被 iPhone 和本机硬解同时接受：先按硬解能力自动挑一个能解的分辨率/帧率，
 * 连上后若收到视频数据却一直不出首帧（或解码器配置失败），就自动降低一档清晰度并重连，
 * 成功后记住这组参数，下次直接使用。
 */
object AutoVideo {
    private const val PREFS = "diplay_lite"
    private const val KEY_PREFIX = "auto_video_profile_"

    data class Profile(val width: Int, val height: Int, val fps: Int) {
        override fun toString(): String = "${width}×${height} @ ${fps}帧"
    }

    interface Limits {
        fun supports(width: Int, height: Int, fps: Int): Boolean
    }

    class Probe(val name: String, val limits: Limits?)

    private val SCALES = intArrayOf(100, 80, 70, 60, 50)

    fun probe(mime: String): Probe =
        if (Build.VERSION.SDK_INT < 21) Probe("legacy", null) else probeApi21(mime)

    @TargetApi(21)
    private fun probeApi21(mime: String): Probe {
        var softwareFallback: MediaCodecInfo? = null
        try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in infos) {
                if (info.isEncoder) continue
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                val lower = info.name.lowercase()
                if (lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.contains("ffmpeg")) {
                    if (softwareFallback == null) softwareFallback = info
                    continue
                }
                val limits = limitsOf(info, mime)
                if (limits != null) return Probe(info.name, limits)
                if (softwareFallback == null) softwareFallback = info
            }
            softwareFallback?.let { info ->
                val limits = limitsOf(info, mime)
                if (limits != null) return Probe(info.name, limits)
            }
        } catch (error: Throwable) {
            android.util.Log.w("CarHub-AutoVideo", "capability query unavailable", error)
        }
        return Probe("unavailable", null)
    }

    @TargetApi(21)
    private fun limitsOf(info: MediaCodecInfo, mime: String): Limits? {
        val caps = try {
            info.getCapabilitiesForType(mime).videoCapabilities
        } catch (error: Throwable) {
            return null
        }
        return object : Limits {
            override fun supports(width: Int, height: Int, fps: Int): Boolean = try {
                caps.isSizeSupported(width, height) &&
                    caps.areSizeAndRateSupported(width, height, fps.toDouble())
            } catch (error: Throwable) {
                false
            }
        }
    }

    private fun even(value: Int): Int = maxOf(2, value and -2)

    fun choose(
        width: Int,
        height: Int,
        fps: Int,
        ceilingPercent: Int,
        limits: Limits?,
        maxFps: Int = fps,
    ): Profile {
        require(width > 0 && height > 0) { "invalid video size" }
        if (limits == null) {
            // 查不到硬解能力时不做能力挑选，但上限与帧率封顶仍要遵守（调用方通常已退回手动模式）。
            val scale = ceilingPercent.coerceIn(10, 100)
            return Profile(even(width * scale / 100), even(height * scale / 100), minOf(fps, maxFps))
        }
        val usableFps = minOf(fps, maxFps)
        for (scale in SCALES) {
            if (scale > ceilingPercent) continue
            val w = even(width * scale / 100)
            val h = even(height * scale / 100)
            if (usableFps >= 60 && limits.supports(w, h, 60)) return Profile(w, h, 60)
            if (limits.supports(w, h, 30)) return Profile(w, h, 30)
        }
        val longSide = if (width >= height) 1280 else 800
        val shortSide = if (width >= height) 800 else 1280
        val ratio = minOf(
            ceilingPercent / 100.0,
            minOf(longSide.toDouble() / width, shortSide.toDouble() / height),
        )
        return Profile(even((width * ratio).toInt()), even((height * ratio).toInt()), 30)
    }

    fun nextCeiling(width: Int, baseWidth: Int): Int {
        val current = if (baseWidth <= 0) 100 else width * 100 / baseWidth
        for (scale in intArrayOf(80, 70, 60, 50, 40)) {
            if (scale < current) return scale
        }
        return maxOf(10, current - 10)
    }

    private fun memoryKey(context: Context, mime: String, probeName: String, base: Profile): String {
        val raw = "${Build.FINGERPRINT}|$mime|$probeName|${base.width}x${base.height}@${base.fps}"
        return KEY_PREFIX + Integer.toHexString(raw.hashCode())
    }

    fun loadRemembered(
        context: Context,
        mime: String,
        probeName: String,
        base: Profile,
        limits: Limits?,
        maxFps: Int = base.fps,
    ): Profile? {
        val raw = CarHubPrefs.of(context, PREFS)
            .getString(memoryKey(context, mime, probeName, base), null) ?: return null
        val parts = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 3) return null
        val profile = Profile(parts[0], parts[1], parts[2])
        if (profile.width <= 0 || profile.height <= 0 || profile.width > base.width || profile.height > base.height) {
            return null
        }
        if (profile.fps > base.fps || profile.fps > maxFps) return null
        if (limits != null && !limits.supports(profile.width, profile.height, profile.fps)) return null
        return profile
    }

    fun saveRemembered(context: Context, mime: String, probeName: String, base: Profile, profile: Profile) {
        CarHubPrefs.of(context, PREFS).edit()
            .putString(memoryKey(context, mime, probeName, base), "${profile.width},${profile.height},${profile.fps}")
            .apply()
    }

    fun forgetRemembered(context: Context, mime: String, probeName: String, base: Profile) {
        CarHubPrefs.of(context, PREFS).edit()
            .remove(memoryKey(context, mime, probeName, base))
            .apply()
    }
}
