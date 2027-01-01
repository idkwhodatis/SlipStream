package io.github.cfraz89.slipstream

import io.github.cfraz89.slipstream.Projection.End
import io.github.cfraz89.slipstream.Projection.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionTest {
    @Test
    fun manualReconnectStartsWithScreenAndEscalatesOnlyAfterLocalRecovery() {
        val reconnect = ScreenReconnect()
        val first = reconnect.request(1_000) as ScreenReconnect.Decision.Screen
        assertEquals(ScreenReconnect.Decision.Busy, reconnect.request(1_001))
        assertFalse(reconnect.finish(first.id + 1, true, 2_000))
        assertEquals(first.id, reconnect.pending)
        assertTrue(reconnect.finish(first.id, true, 2_000))
        assertEquals(ScreenReconnect.Decision.Full, reconnect.request(2_001))
        val later = reconnect.request(32_000) as ScreenReconnect.Decision.Screen
        assertFalse(reconnect.finish(first.id, true, 32_001))
        assertTrue(reconnect.finish(later.id, false, 32_002))
        assertTrue(reconnect.request(32_003) is ScreenReconnect.Decision.Screen)
    }

    @Test
    fun disconnectWinsAtEveryNegotiationAndStreamingStage() {
        for (phase in Phase.entries.takeWhile { it < Phase.STOPPING }) {
            val old = Projection()
            for (next in Phase.entries.drop(1).take(phase.ordinal)) assertTrue(old.advance(next))
            assertEquals(phase, old.phase)
            assertTrue(old.stop(End.DISCONNECT))
            assertFalse(old.stop(End.TRANSPORT))
            assertFalse(old.stop(End.RECONNECT))
            assertEquals(End.DISCONNECT, old.reason)
            assertTrue(old.finish())
            val current = Projection()
            assertFalse(old.finish())
            Phase.entries.forEach { assertFalse(old.advance(it)) }
            assertTrue(current.advance(Phase.JOINING))
        }
    }

    @Test
    fun duplicateCallbacksCannotSkipNegotiationOrClaimStability() {
        val owner = Projection()
        assertFalse(owner.advance(Phase.ENCODING))
        assertTrue(owner.advance(Phase.JOINING))
        assertTrue(owner.advance(Phase.AIRPLAY))
        assertFalse(owner.advance(Phase.AIRPLAY))
        assertTrue(owner.advance(Phase.ENCODING))
        assertFalse(owner.advance(Phase.STABLE))
        assertTrue(owner.advance(Phase.RELAYING))
        assertTrue(owner.advance(Phase.STABLE))
        assertTrue(owner.stop(End.TRANSPORT))
        assertFalse(owner.stop(End.DISCONNECT))
        assertEquals(End.DISCONNECT, owner.reason)
    }

    @Test
    fun actionMustMatchBothAddressAndGeneration() {
        val policy = Recovery()
        assertTrue(policy.acceptsAction("A", "A/2", 2, "A"))
        assertFalse(policy.acceptsAction("A", "A/2", 3, "A"))
        assertFalse(policy.acceptsAction("A", "A/2", 2, "B"))
        assertFalse(policy.acceptsAction(null, null, 0, null))
    }

    @Test
    fun receiverRestartsShareABudgetUntilStableOrExplicitRetry() {
        val policy = Recovery()
        assertEquals(2_000L, policy.retryAfter("A", false, -1))
        assertEquals(5_250L, policy.retryAfter("A", false, 250))
        assertEquals(12_500L, policy.retryAfter("A", false, 600))
        assertNull(policy.retryAfter("A", false, 0))
        assertTrue(policy.blocked("A"))
        assertFalse(policy.blocked("B"))
        policy.reset("A")
        assertFalse(policy.blocked("A"))
        assertEquals(2_100L, policy.retryAfter("A", false, 100))
        assertEquals(2_000L, policy.retryAfter("A", true, 0))
        policy.deny("B")
        assertNull(policy.retryAfter("B", true, 0))
        policy.reset("A")
        assertTrue(policy.blocked("B"))
        policy.reset("B")
        assertFalse(policy.blocked("B"))
    }
}
