package io.github.gcbond.openhc.common

import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 无线资源协调器的交接语义：停旧端不能在调用线程（实际是主线程）上阻塞，
 * 新端在真正占用无线前要等旧端停稳。
 */
class WirelessResourceHubTest {

    @Before
    fun setUp() {
        WirelessResourceHub.resetForTests()
    }

    @After
    fun tearDown() {
        WirelessResourceHub.resetForTests()
    }

    @Test
    fun acquireDoesNotBlockCallerWhileStoppingPrevious() {
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        WirelessResourceHub.register(WirelessResourceHub.HICAR) {
            release.await(2, TimeUnit.SECONDS)
            stopped.countDown()
        }
        WirelessResourceHub.acquire(WirelessResourceHub.HICAR)

        val start = System.nanoTime()
        val previous = WirelessResourceHub.acquire(WirelessResourceHub.CARPLAY)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L

        assertEquals(WirelessResourceHub.HICAR, previous)
        assertTrue(elapsedMs < 200, "acquire 不应等旧端停止，实际耗时 ${elapsedMs}ms")
        assertTrue(WirelessResourceHub.isHandoffPending(WirelessResourceHub.CARPLAY))
        assertEquals(WirelessResourceHub.CARPLAY, WirelessResourceHub.owner)

        release.countDown()
        assertTrue(WirelessResourceHub.awaitHandoff(WirelessResourceHub.CARPLAY, 3_000))
        assertTrue(stopped.await(200, TimeUnit.MILLISECONDS))
        assertFalse(WirelessResourceHub.isHandoffPending(WirelessResourceHub.CARPLAY))
    }

    @Test
    fun newHolderWaitsForOldSideToFinishStopping() {
        val stopped = CountDownLatch(1)
        WirelessResourceHub.register(WirelessResourceHub.HICAR) {
            Thread.sleep(150)
            stopped.countDown()
        }
        WirelessResourceHub.acquire(WirelessResourceHub.HICAR)
        WirelessResourceHub.shutdown(WirelessResourceHub.HICAR)

        WirelessResourceHub.acquire(WirelessResourceHub.CARPLAY)
        assertTrue(WirelessResourceHub.awaitHandoff(WirelessResourceHub.CARPLAY, 3_000))
        assertEquals(0L, stopped.count, "awaitHandoff 返回时旧端应已停止")
        assertFalse(WirelessResourceHub.isHandoffPending(WirelessResourceHub.CARPLAY))
    }

    @Test
    fun shutdownDoesNotBlockAndIsIdempotent() {
        val stopped = CountDownLatch(1)
        WirelessResourceHub.register(WirelessResourceHub.CARLINK) {
            Thread.sleep(250)
            stopped.countDown()
        }
        WirelessResourceHub.acquire(WirelessResourceHub.CARLINK)

        val start = System.nanoTime()
        WirelessResourceHub.shutdown(WirelessResourceHub.CARLINK)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue(elapsedMs < 150, "shutdown 不应阻塞调用线程，实际耗时 ${elapsedMs}ms")
        assertNull(WirelessResourceHub.owner)

        // 第二次调用不是持有者，不应再排一次停栈
        WirelessResourceHub.shutdown(WirelessResourceHub.CARLINK)
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun homeKeepsStandbyOwnerUntouched() {
        WirelessResourceHub.standbyOwner = WirelessResourceHub.CARPLAY
        WirelessResourceHub.acquire(WirelessResourceHub.CARPLAY)

        WirelessResourceHub.onHomeShown()

        assertEquals(WirelessResourceHub.CARPLAY, WirelessResourceHub.owner)
        assertTrue(WirelessResourceHub.isHeldBy(WirelessResourceHub.CARPLAY))
    }
}
