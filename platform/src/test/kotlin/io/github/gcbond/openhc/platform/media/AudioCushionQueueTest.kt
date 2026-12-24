package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 无线抗卡顿缓冲的纯逻辑：播放中加厚只抬门槛、不动已经攒下的数据；门槛抬高后要攒够才出声。
 */
class AudioCushionQueueTest {

    private fun queue(start: Int = 80, target: Int = 100, max: Int = 300, now: () -> Long = { 0L }) =
        AudioJitterQueue(
            start = start,
            target = target,
            max = max,
            trimHoldMillis = 2_000,
            trimSpacingMillis = 200,
            trimStepFrames = 20,
            startWindowMillis = 1_000,
            clockNanos = now,
        )

    @Test
    fun raisingFloorsKeepsBufferedData() {
        val q = queue()
        // 先攒到刚够起播（80 帧）。
        q.offer(ByteArray(80 * 4), 80)
        assertTrue(q.isReleasing, "80 帧就够 80 帧门槛，开始放")
        // 播放线程取走一块后还剩一半。
        q.take(0)
        val left = q.bufferedFrames
        // 加厚到 600ms（48k 下是 28800 帧起播，这只是按帧数模拟）。
        assertTrue(q.raiseFloors(600, 700, 800), "门槛变高算真的抬了")
        assertEquals(left, q.bufferedFrames, "加厚不清队列")
        assertEquals(600, q.startFrames)
        assertEquals(700, q.targetFrames)
        assertEquals(800, q.maxFrames)
    }

    @Test
    fun raisingToSameOrLowerIsIgnored() {
        val q = queue()
        assertTrue(q.raiseFloors(600, 700, 800))
        assertFalse(q.raiseFloors(600, 700, 800), "一样高不算抬")
        assertFalse(q.raiseFloors(300, 400, 500), "往低调直接被拒")
        assertEquals(600, q.startFrames)
    }

    @Test
    fun afterRaiseItWaitsForTheNewStartFrames() {
        val q = queue()
        q.offer(ByteArray(80 * 4), 80)
        q.take(0)
        q.onStarved()
        assertFalse(q.isReleasing, "放空后重新攒")
        // 加厚到 200 帧起播。
        assertTrue(q.raiseFloors(200, 240, 300))
        q.offer(ByteArray(100 * 4), 100)
        assertFalse(q.isReleasing, "只有 100 帧，还不够新的 200 帧门槛")
        q.offer(ByteArray(100 * 4), 100)
        assertTrue(q.isReleasing, "攒够 200 帧就出声")
    }
}
