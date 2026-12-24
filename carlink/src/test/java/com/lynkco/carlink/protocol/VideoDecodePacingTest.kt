package com.lynkco.carlink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoDecodePacingTest {

    @Test
    fun frameReleasePacerSpacesBurstsAndShedsBeyondTwoIntervals() {
        val pacer = FrameReleasePacer(60f)
        val now = 1_000_000_000L
        val t1 = pacer.schedule(now)
        val t2 = pacer.schedule(now)
        val t3 = pacer.schedule(now)
        val t4 = pacer.schedule(now)

        assertEquals(now, t1)
        assertNotNull(t2)
        assertNotNull(t3)
        assertTrue(t2!! > t1!!)
        assertTrue(t3!! > t2)
        // 4th frame in same instant exceeds 2 VSync intervals -> shed cleanly
        assertNull(t4)

        pacer.reset()
        assertEquals(now + 50_000_000L, pacer.schedule(now + 50_000_000L))
    }

    @Test
    fun keyframeRepairTrackerConfirmsOnlyOnMatchingOrLaterPts() {
        val tracker = KeyframeRepairTracker()
        assertFalse(tracker.awaitingOutput)
        assertFalse(tracker.keyframeDecoded)

        tracker.onKeyframeFed(ptsUs = 500_000L)
        assertTrue(tracker.awaitingOutput)
        assertFalse(tracker.keyframeDecoded)

        // Older queued frames before the IDR must not falsely confirm repair
        assertFalse(tracker.onFrameRendered(480_000L))
        assertFalse(tracker.onFrameRendered(499_999L))
        assertTrue(tracker.awaitingOutput)
        assertFalse(tracker.keyframeDecoded)

        // Frame at or past IDR PTS confirms repair exactly once
        assertTrue(tracker.onFrameRendered(500_000L))
        assertFalse(tracker.awaitingOutput)
        assertTrue(tracker.keyframeDecoded)
        assertFalse(tracker.onFrameRendered(516_666L))

        tracker.reset()
        assertFalse(tracker.awaitingOutput)
        assertFalse(tracker.keyframeDecoded)
    }

    @Test
    fun keyframeRepairTrackerFallsBackWhenCodecZeroesTimestamps() {
        val tracker = KeyframeRepairTracker()
        tracker.onKeyframeFed(ptsUs = 900_000L)

        for (i in 1 until KeyframeRepairTracker.RENDERS_BEFORE_TIMESTAMPS_DISBELIEVED) {
            assertFalse("render #$i should still wait", tracker.onFrameRendered(0L))
        }
        assertTrue(tracker.onFrameRendered(0L))
        assertTrue(tracker.keyframeDecoded)
        assertTrue(tracker.timestampsUnusable)

        // Subsequent IDR confirms immediately once timestamps are known unusable
        tracker.onKeyframeFed(ptsUs = 1_500_000L)
        assertTrue(tracker.onFrameRendered(0L))

        // Reset clears disbelievedTimestamps for a newly rebuilt codec
        tracker.reset()
        assertFalse(tracker.timestampsUnusable)
    }

    @Test
    fun pacerAndTrackerHandleNegativeMonotonicTimestampsSafely() {
        val pacer = FrameReleasePacer(60f)
        val negNow = -5_000_000_000L
        assertEquals(negNow, pacer.schedule(negNow))

        val tracker = KeyframeRepairTracker()
        tracker.onKeyframeFed(ptsUs = -1L)
        assertTrue(tracker.awaitingOutput)
        assertFalse(tracker.onFrameRendered(-2L))
        assertTrue(tracker.onFrameRendered(-1L))
        assertFalse(tracker.awaitingOutput)
    }

    @Test
    fun videoFeedQueuePolicyBoundsCapacitySafely() {
        assertEquals(30, VideoFeedQueuePolicy.capacityFor(60))
        assertEquals(15, VideoFeedQueuePolicy.capacityFor(30))
        assertEquals(VideoFeedQueuePolicy.MIN_CAPACITY, VideoFeedQueuePolicy.capacityFor(0))
        assertEquals(VideoFeedQueuePolicy.MIN_CAPACITY, VideoFeedQueuePolicy.capacityFor(-10))
        assertEquals(VideoFeedQueuePolicy.MAX_CAPACITY, VideoFeedQueuePolicy.capacityFor(120))
    }
}
