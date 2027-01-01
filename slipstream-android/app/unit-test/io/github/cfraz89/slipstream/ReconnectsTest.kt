package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ReconnectsTest {
    @Test
    fun retriesOnlyUnexpectedAdapterScreenLossAndStopsAfterThreeWindows() {
        val closed = "Screen socket closed by accessory"
        assertTrue(Reconnects.recoverScreen("AutoKit_123", true, closed))
        assertTrue(Reconnects.recoverScreen("AUTOKIT", true, "Screen transmit stalled"))
        assertFalse(Reconnects.recoverScreen("AutoKit", false, closed))
        assertFalse(Reconnects.recoverScreen("Other", true, closed))
        assertFalse(Reconnects.recoverScreen("AutoKit", true, "Stopped"))
        assertTrue(Reconnects.recoverScreen("AutoKit", true, "Stopped", requested = true))
        assertFalse(Reconnects.recoverScreen("AutoKit", false, "Stopped", requested = true))
        assertFalse(Reconnects.recoverScreen("Other", true, "Stopped", requested = true))
        assertFalse(Reconnects.recoverScreen("AutoKit", true, null))
        assertTrue((0..3).map(Reconnects::screenDelay) == listOf(5000L, 12000L, 24000L, null))
    }

    @Test
    fun resetAndBusyWindowsDoNotSpendDialAttempts() {
        val initial = Reconnects.ScreenRetry(0)
        assertEquals(Reconnects.RetryAction.WAIT, initial.action(5_000, true, true))
        assertEquals(Reconnects.RetryAction.WAIT, initial.action(35_000, true, true))
        assertEquals(Reconnects.RetryAction.DIAL, initial.action(36_000, false, true))
        val first = initial.dialStarted()
        assertEquals(Reconnects.RetryAction.RESET, first.action(48_000, false, true))
        val reset = first.resetStarted()
        assertEquals(1, reset.attempts)
        assertEquals(Reconnects.RetryAction.WAIT, reset.action(60_000, true, false))
        assertEquals(Reconnects.RetryAction.DIAL, reset.action(61_000, false, true))
        val exhausted = reset.dialStarted().dialStarted()
        assertEquals(Reconnects.RetryAction.WAIT, exhausted.action(100_000, true, true))
        assertEquals(Reconnects.RetryAction.EXHAUSTED, exhausted.action(101_000, false, true))
        assertEquals(Reconnects.RetryAction.EXHAUSTED, initial.action(120_000, true, true))
    }

    @Test
    fun inboundLeaseDefersRecoveryWithoutSpendingOrResettingTheBudget() {
        val budget = Reconnects.ScreenRetry(0L).dialStarted()
        val inbound = InboundIapWindow(117_000L)
        assertTrue(inbound.listen(118_000L))
        assertEquals(1_000L, budget.inboundGrace(120_000L, inbound.waitMs(120_000L)))
        assertEquals(1, budget.attempts)
        assertFalse(budget.cycled)
        // An expired peer no longer holds off the decision.
        assertNull(budget.inboundGrace(137_000L, inbound.waitMs(137_000L)))
        assertEquals(Reconnects.RetryAction.EXHAUSTED, budget.action(137_000L, false, true))
        // Fresh incoming sockets cannot keep extending the same automatic recovery.
        val next = InboundIapWindow(139_500L)
        assertEquals(500L, budget.inboundGrace(139_500L, next.waitMs(139_500L)))
        assertNull(budget.inboundGrace(140_000L, next.waitMs(140_000L)))
    }

    private val iap = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")
    private val handsFree = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")

    @Test
    fun aDeviceWithAudioIsAndroidsToReconnect() = assertTrue(Reconnects.byAndroid(listOf(iap, handsFree)))

    @Test
    fun oneWithOnlyIapOrNothingListedIsnt() {
        assertFalse(Reconnects.byAndroid(listOf(iap)))
        assertFalse(Reconnects.byAndroid(emptyList()))
    }
}
