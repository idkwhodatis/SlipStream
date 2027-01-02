package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.Closeable
import java.io.IOException

class IapRelayStartupTest {
    private class Endpoint : Closeable {
        var closes = 0
        override fun close() { closes++ }
    }

    @Test fun failedBluetoothOutputClosesBothEndsBeforeNativeTakesOwnership() {
        val ours = Endpoint()
        val core = Endpoint()
        val disconnected = IOException("RFCOMM closed")
        assertSame(disconnected, assertThrows(IOException::class.java) {
            startIapRelay(ours, core) { _, _ -> throw disconnected }
        })
        assertEquals(1, ours.closes)
        assertEquals(1, core.closes)
    }

    @Test fun refusedNativeSessionClosesLocalRelay() {
        val ours = Endpoint()
        val core = Endpoint()
        assertThrows(IOException::class.java) { startIapRelay(ours, core) { _, _ -> 0 } }
        assertEquals(1, ours.closes)
        assertEquals(1, core.closes)
    }

    @Test fun liveNativeSessionLeavesLocalRelayOwnedByItsPumps() {
        val ours = Endpoint()
        val core = Endpoint()
        assertEquals(42L, startIapRelay(ours, core) { _, _ -> 42 })
        assertEquals(0, ours.closes)
        assertEquals(1, core.closes)
    }
}
