package app.jarvis.mobile.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerGateTest {

    private var now = 10_000L
    private val gate = TriggerGate(5_000) { now }

    @Test
    fun triggersWithinTheCooldownAreRejected() {
        assertTrue(gate.tryAccept().accepted)
        now += 1_000
        val second = gate.tryAccept()
        assertFalse(second.accepted)
        assertEquals(4_000, second.remainingMs)
        now += 3_999
        assertFalse(gate.tryAccept().accepted)
        now += 1
        assertTrue(gate.tryAccept().accepted)
    }

    @Test
    fun rejectedTriggersDoNotExtendTheCooldown() {
        assertTrue(gate.tryAccept().accepted)
        now += 4_000
        assertFalse(gate.tryAccept().accepted)
        now += 1_000
        assertTrue(gate.tryAccept().accepted)
    }

    @Test
    fun zeroCooldownAcceptsEverything() {
        gate.cooldownMs = 0
        repeat(3) { assertTrue(gate.tryAccept().accepted) }
    }

    @Test
    fun resetForgetsTheLastTrigger() {
        assertTrue(gate.tryAccept().accepted)
        gate.reset()
        assertTrue(gate.tryAccept().accepted)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeCooldownIsRejected() {
        gate.cooldownMs = -1
    }
}
