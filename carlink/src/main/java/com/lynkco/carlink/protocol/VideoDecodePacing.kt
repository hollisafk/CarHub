package com.lynkco.carlink.protocol

/**
 * Spaces short Wi-Fi decode bursts across adjacent display VSync intervals without building up
 * a delayed presentation queue.
 *
 * Adapted from MiAuto / Open Headunit's FrameReleasePacer:
 * - Returns a monotonic presentation timestamp (in nanoseconds, suitable for
 *   `MediaCodec.releaseOutputBuffer(index, renderTimestampNs)`) spaced by one display refresh.
 * - Returns `null` when the surface already has more than 2 refresh intervals queued, signaling
 *   the caller to drop the *already-decoded* frame (`releaseOutputBuffer(index, false)`) without
 *   corrupting the H.264 reference chain.
 */
internal class FrameReleasePacer(refreshRateHz: Float = 60f) {
    private val intervalNs: Long =
        (1_000_000_000.0 / refreshRateHz.takeIf { it.isFinite() && it in 24f..240f }.let { it ?: 60f }).toLong()
    private var hasNext: Boolean = false
    private var nextNs: Long = 0L

    @Synchronized
    fun schedule(nowNs: Long): Long? {
        val target = if (!hasNext || nowNs > nextNs) nowNs else nextNs
        if (target - nowNs > intervalNs * 2L) return null
        nextNs = target + intervalNs
        hasNext = true
        return target
    }

    @Synchronized
    fun reset() {
        hasNext = false
        nextNs = 0L
    }
}

/**
 * Distinguishes an IDR keyframe that was merely fed to the codec from one that actually produced
 * a rendered output frame.
 *
 * A damaged/holed IDR (lost middle packet) still carries an IDR NAL header and gets fed, yet
 * decodes to nothing. Confirming repair only when output PTS >= pendingPtsUs prevents premature
 * "repaired" state and allows timely re-requesting of a clean IDR without blindly rebuilding
 * MediaCodec.
 */
internal class KeyframeRepairTracker {
    private var hasPending: Boolean = false
    private var pendingPtsUs: Long = 0L
    private var decoded: Boolean = false
    private var rendersWhilePending: Int = 0
    private var disbelievedTimestamps: Boolean = false

    val keyframeDecoded: Boolean
        @Synchronized get() = decoded

    val awaitingOutput: Boolean
        @Synchronized get() = hasPending

    val timestampsUnusable: Boolean
        @Synchronized get() = disbelievedTimestamps

    @Synchronized
    fun onKeyframeFed(ptsUs: Long) {
        hasPending = true
        pendingPtsUs = ptsUs
        rendersWhilePending = 0
    }

    /**
     * Call whenever a decoded frame is released for rendering.
     * @return true once when a pending IDR is confirmed repaired at the output.
     */
    @Synchronized
    fun onFrameRendered(ptsUs: Long): Boolean {
        if (!hasPending) return false
        if (!disbelievedTimestamps && ptsUs < pendingPtsUs) {
            rendersWhilePending++
            if (rendersWhilePending < RENDERS_BEFORE_TIMESTAMPS_DISBELIEVED) return false
            disbelievedTimestamps = true
        }
        hasPending = false
        rendersWhilePending = 0
        decoded = true
        return true
    }

    @Synchronized
    fun reset() {
        hasPending = false
        pendingPtsUs = 0L
        rendersWhilePending = 0
        decoded = false
        disbelievedTimestamps = false
    }

    companion object {
        const val RENDERS_BEFORE_TIMESTAMPS_DISBELIEVED = 30
    }
}

/**
 * Input feed queue sizing & patience policy.
 *
 * Keeps enough headroom (~500ms) ahead of the hardware decoder so brief 820A stalls never shed
 * undecoded P-frames (which corrupt the entire GOP); any backlog is shed harmlessly at the
 * *decoded output* side instead.
 */
internal object VideoFeedQueuePolicy {
    const val FRAME_QUEUE_MS = 500
    const val MIN_CAPACITY = 15
    const val MAX_CAPACITY = 36
    const val INPUT_DEQUEUE_RETRY_COUNT = 24
    const val INPUT_DEQUEUE_STEP_US = 8_000L

    fun capacityFor(fps: Int): Int {
        val safeFps = if (fps > 0) fps else MIN_CAPACITY
        return (safeFps * FRAME_QUEUE_MS / 1000).coerceIn(MIN_CAPACITY, MAX_CAPACITY)
    }
}
