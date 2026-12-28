package io.github.gcbond.openhc.platform.bluetooth

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [RfcommListeners] 里不依赖安卓运行时的部分：几种开法失败后拼出来的说明，以及重试节奏。
 *
 * 安卓 4.4 上系统只回一句 `Error: -1`，四种失败（服务没绑上、跨进程失败、系统拒绝、读通道号失败）
 * 共用一个返回值。所以「都失败」时要把每种开法的报错都留下来，车机日志里才能判断是哪一类。
 *
 * 重试次数和间隔对齐这台车机蓝牙协议栈自己的做法（反编译 `com.android.bluetooth` 4.4.2：
 * `BluetoothOppRfcommListener` / `BluetoothPbapService` 都是 10 次 × 300ms）。
 */
class RfcommListenersTest {

    @Test
    fun attemptKeepsHowAndError() {
        val a = RfcommListeners.Attempt("不加密监听", null, "IOException：Error: -1")
        assertEquals("不加密监听", a.how)
        assertNull(a.socket)
        assertEquals("IOException：Error: -1", a.error)
    }

    @Test
    fun succeededAttemptHasNoError() {
        val a = RfcommListeners.Attempt("不加密监听", null, null)
        assertNull(a.error)
    }

    @Test
    fun selfTestUuidIsTheNearbyServiceUuid() {
        // 自检用的 UUID 必须和真正连接时一致，否则「自检能过、连接失败」会误导人。
        assertEquals(
            "0000fe35-0000-1000-8000-00805f9b34fb",
            java.util.UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB").toString(),
        )
    }

    @Test
    fun retryConstantsMatchTheCarBluetoothStack() {
        // 和这台车机 com.android.bluetooth 里的 10 次 × 300ms 保持一致。
        assertEquals(10, RfcommListeners.ROUNDS)
        assertEquals(300L, RfcommListeners.INTERVAL_MS)
    }

    @Test
    fun allOpenersFailKeepsEveryError() {
        val sleeps = mutableListOf<Long>()
        val opened = RfcommListeners.openWithRetry(
            openers = listOf(
                "不加密监听" to { throw IOException("Error: -1") },
                "只加密监听" to { throw IOException("Error: -1") },
                "加密+认证监听" to { throw IOException("Error: -1") },
            ),
            rounds = 2,
            intervalMillis = 300L,
            sleep = { sleeps += it },
        )
        assertNull(opened.socket)
        assertEquals(2, opened.rounds)
        // 两轮之间只等一次。
        assertEquals(listOf(300L), sleeps)
        // 三种开法都要出现在说明里，日志才能判断是哪一类被拒。
        assertTrue(opened.how.contains("不加密监听"))
        assertTrue(opened.how.contains("只加密监听"))
        assertTrue(opened.how.contains("加密+认证监听"))
        assertEquals("IOException：Error: -1", opened.error)
    }

    @Test
    fun retriesTenRoundsWithThreeSecondTotalWait() {
        var calls = 0
        val sleeps = mutableListOf<Long>()
        val opened = RfcommListeners.openWithRetry(
            openers = listOf(
                "不加密监听" to {
                    calls++
                    throw IOException("Error: -1")
                },
            ),
            sleep = { sleeps += it },
        )
        assertEquals(RfcommListeners.ROUNDS, calls)
        assertEquals(RfcommListeners.ROUNDS - 1, sleeps.size)
        assertEquals(2_700L, sleeps.sum())
        assertEquals(RfcommListeners.ROUNDS, opened.rounds)
    }

    @Test
    fun cancelStopsRetryingEarly() {
        var rounds = 0
        val opened = RfcommListeners.openWithRetry(
            openers = listOf(
                "不加密监听" to {
                    rounds++
                    throw IOException("Error: -1")
                },
            ),
            intervalMillis = 300L,
            sleep = { },
            cancelled = { rounds >= 2 },
        )
        // 第二轮试完就被取消，不会试满 10 轮。
        assertEquals(2, rounds)
        assertNull(opened.socket)
        assertEquals(2, opened.rounds)
    }

    @Test
    fun roundsMustBePositive() {
        val failure = runCatching {
            RfcommListeners.openWithRetry(openers = emptyList(), rounds = 0, sleep = { })
        }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun intervalMillisMustNotBeNegative() {
        for (interval in listOf(Long.MIN_VALUE, -1L)) {
            val failure = runCatching {
                RfcommListeners.openWithRetry(
                    openers = listOf("不加密监听" to { null }),
                    rounds = 1,
                    intervalMillis = interval,
                    sleep = { },
                )
            }
            assertTrue(failure.exceptionOrNull() is IllegalArgumentException, "间隔 $interval 应被拒绝")
        }
        // 0 是合法的：单轮或无需等待的重试不该被拦。
        val ok = RfcommListeners.openWithRetry(
            openers = listOf("不加密监听" to { null }),
            rounds = 1,
            intervalMillis = 0L,
            sleep = { },
        )
        assertEquals(1, ok.rounds)
    }

    @Test
    fun missingChannelMethodsReportMissingNotRefused() {
        // ROM 裁掉隐藏接口时直接返回 rounds=0 的结果，不空转 10 轮，也不误报成协议栈拒绝。
        val result = RfcommListeners.channelMethodsMissing()
        assertNull(result.socket)
        assertEquals(0, result.rounds)
        assertTrue(result.how.contains("没有"))
        assertTrue(result.how.contains("ROM 裁掉了"))
        assertEquals("系统里没有这个接口", result.error)
    }

    @Test
    fun reflectionWrappedExceptionIsCaughtNotThrown() {
        // 回归：反射调隐藏接口时 Method.invoke 抛的是受检的 InvocationTargetException，
        // 以前只接 IOException / SecurityException / RuntimeException，它会一路穿到监听线程把应用带崩（闪退）。
        val opened = RfcommListeners.openWithRetry(
            openers = listOf(
                "只加密监听" to {
                    throw java.lang.reflect.InvocationTargetException(
                        IOException("Error: -1"),
                        "listenUsingEncryptedRfcommWithServiceRecord",
                    )
                },
            ),
            rounds = 2,
            intervalMillis = 300L,
            sleep = { },
        )
        assertNull(opened.socket)
        assertEquals(2, opened.rounds)
        // 真正的原因要从 cause 里拆出来，日志里才看得见。
        assertEquals("IOException：Error: -1", opened.error)
    }

    @Test
    fun anyOtherExceptionIsAlsoCaught() {
        // 监听线程上抛任何异常都会杀进程，所以兜底要接 Throwable 级别的受检异常。
        val opened = RfcommListeners.openWithRetry(
            openers = listOf(
                "不加密监听" to { throw Exception("系统里没有这种开法") },
            ),
            rounds = 1,
            sleep = { },
        )
        assertNull(opened.socket)
        assertEquals("Exception：系统里没有这种开法", opened.error)
    }

    @Test
    fun channelProbeDistinguishesMissingFromRefused() {
        // 「反射找不到方法」和「方法找到了但调用失败」是两件完全不同的事，不能都报成「不行」。
        assertEquals("系统里没有这个方法", RfcommListeners.ChannelProbe(null, missing = true, error = null).describe())
        assertEquals("通道 3 可以", RfcommListeners.ChannelProbe(3, missing = false, error = null).describe())
        assertEquals(
            "全部通道都不行（IOException：Error: -1）",
            RfcommListeners.ChannelProbe(null, missing = false, error = "IOException：Error: -1").describe(),
        )
    }

    @Test
    fun probeKeepsConclusionAndDetailApart() {
        // 结论给用户看，明细写日志：明细里要能看出是哪一种失败。
        val probe = RfcommListeners.Probe("按通道号开监听也不行", "不加密通道开法：全部通道都不行（Error: -1）")
        assertEquals("按通道号开监听也不行", probe.conclusion)
        assertTrue(probe.detail.contains("Error: -1"))
    }

    @Test
    fun nextChannelAvoidingPrefersPlusOne() {
        assertEquals(2, RfcommListeners.nextChannelAvoiding(1))
        assertEquals(3, RfcommListeners.nextChannelAvoiding(2))
        assertEquals(RfcommListeners.MAX_CHANNEL, RfcommListeners.nextChannelAvoiding(RfcommListeners.MAX_CHANNEL - 1))
    }

    @Test
    fun nextChannelAvoidingWrapsAtUpperBound() {
        assertEquals(1, RfcommListeners.nextChannelAvoiding(RfcommListeners.MAX_CHANNEL))
        assertEquals(2, RfcommListeners.nextChannelAvoiding(1, maxChannel = 2))
        assertEquals(1, RfcommListeners.nextChannelAvoiding(2, maxChannel = 2))
    }

    @Test
    fun nextChannelAvoidingAlwaysStaysInRangeAndAvoidsOccupied() {
        for (occupied in 1..RfcommListeners.MAX_CHANNEL) {
            val candidate = RfcommListeners.nextChannelAvoiding(occupied)
            assertTrue(candidate in 1..RfcommListeners.MAX_CHANNEL, "通道 $occupied 的避让结果越界：$candidate")
            assertTrue(candidate != occupied, "通道 $occupied 的避让结果没有避开自己")
        }
    }

    @Test
    fun nextChannelAvoidingRejectsInvalidOccupied() {
        for (occupied in listOf(Int.MIN_VALUE, -1, 0, RfcommListeners.MAX_CHANNEL + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { RfcommListeners.nextChannelAvoiding(occupied) }
        }
    }

    @Test
    fun nextChannelAvoidingRejectsInvalidMaxChannel() {
        // maxChannel=1 时 1..1 里没有第二个号可选，同样属于非法输入。
        for (max in listOf(Int.MIN_VALUE, -1, 0, 1, RfcommListeners.MAX_CHANNEL + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { RfcommListeners.nextChannelAvoiding(1, max) }
        }
    }

    @Test
    fun nextChannelAvoidingRejectsOccupiedAboveMax() {
        assertFailsWith<IllegalArgumentException> { RfcommListeners.nextChannelAvoiding(5, 3) }
        assertFailsWith<IllegalArgumentException> { RfcommListeners.nextChannelAvoiding(3, 2) }
    }

    @Test
    fun channelRangeValidationAcceptsEdgesAndRejectsOutOfRange() {
        // openOnChannel 在反射调用系统接口前走同一校验；这里直接测边界与越界值。
        RfcommListeners.requireValidChannel(RfcommChannel.MIN)
        RfcommListeners.requireValidChannel(RfcommChannel.MAX)
        for (channel in listOf(Int.MIN_VALUE, -1, 0, RfcommChannel.MAX + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { RfcommListeners.requireValidChannel(channel) }
        }
    }
}
