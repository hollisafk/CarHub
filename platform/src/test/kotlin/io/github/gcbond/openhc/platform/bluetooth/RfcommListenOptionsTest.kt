package io.github.gcbond.openhc.platform.bluetooth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RfcommListenOptionsTest {

    @Test
    fun defaultsAreValid() {
        val options = RfcommListenOptions()
        assertNull(options.avoidChannel)
        assertEquals(RfcommListeners.ROUNDS, options.rounds)
    }

    @Test
    fun acceptsValidAvoidChannelAndRounds() {
        assertEquals(1, RfcommListenOptions(avoidChannel = RfcommChannel.MIN).avoidChannel)
        assertEquals(30, RfcommListenOptions(avoidChannel = RfcommChannel.MAX).avoidChannel)
        assertEquals(1, RfcommListenOptions(rounds = 1).rounds)
    }

    @Test
    fun rejectsAvoidChannelOutOfRange() {
        for (channel in listOf(Int.MIN_VALUE, -1, 0, RfcommChannel.MAX + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { RfcommListenOptions(avoidChannel = channel) }
        }
    }

    @Test
    fun rejectsNonPositiveRounds() {
        for (rounds in listOf(Int.MIN_VALUE, -1, 0)) {
            assertFailsWith<IllegalArgumentException> { RfcommListenOptions(rounds = rounds) }
        }
    }
}
