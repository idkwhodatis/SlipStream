package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundIapWindowTest {
    @Test fun delayedSocketCreationCannotStartExpiredDial() {
        val window = OutboundIapWindow(100, 12_000, 3_000)
        assertTrue(window.beforeConnect(12_099))
        assertFalse(window.beforeConnect(12_100))
        assertTrue(window.connectExpired(12_100))
        assertFalse(window.connected(12_101))
    }

    @Test fun timelyConnectStartsIndependentElapsedSpeechDeadline() {
        val window = OutboundIapWindow(0, 12_000, 3_000)
        assertTrue(window.connected(11_999))
        assertFalse(window.beforeConnect(11_999))
        assertEquals(1L, window.speechWaitMs(14_998))
        assertTrue(window.spoke(14_998))
        assertFalse(window.spoke(14_998))
    }

    @Test fun delayedFirstByteCannotPromoteEvenBeforeHandlerTimeout() {
        val window = OutboundIapWindow(0, 12_000, 3_000)
        assertTrue(window.connected(100))
        assertEquals(0L, window.speechWaitMs(3_100))
        assertTrue(window.speechExpired(3_100))
        assertFalse(window.spoke(3_100))
        assertFalse(window.spoke(30_000))
    }
}
