package io.github.cfraz89.slipstream

import org.junit.Assert.assertFalse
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
