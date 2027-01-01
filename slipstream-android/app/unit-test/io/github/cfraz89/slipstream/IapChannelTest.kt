package io.github.cfraz89.slipstream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class IapChannelTest {
    private val detect = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)

    @Test
    fun nothingOfWhatItSaysIsLost() {
        val device = PipedOutputStream()
        val ours = PipedInputStream(device)
        device.write(detect)
        val input = spokenOn(ours)!!
        device.write(1)
        device.close()
        assertArrayEquals(detect + 1, input.readBytes())
    }

    @Test
    fun aChannelClosedWithoutAWordIsntOne() {
        assertNull(spokenOn(ByteArrayInputStream(ByteArray(0))))
        val dropped = object : InputStream() {
            override fun read(): Int = throw IOException("closed")
        }
        assertNull(spokenOn(dropped))
    }

    @Test
    fun expiredHandshakeNeverPromotesLateBytes() {
        val inbound = IapHandshake(IapHandshake.Phase.AWAITING_SPEECH)
        assertTrue(inbound.expire(IapHandshake.Phase.AWAITING_SPEECH))
        assertFalse(inbound.spoke())
        assertFalse(inbound.expire(IapHandshake.Phase.AWAITING_SPEECH))

        val outbound = IapHandshake(IapHandshake.Phase.CONNECTING)
        assertTrue(outbound.expire(IapHandshake.Phase.CONNECTING))
        assertFalse(outbound.connected())
        assertFalse(outbound.spoke())
    }

    @Test
    fun inboundLeaseIncludesHandlerQueueDelayAndAllowsSlowValidFirstBytes() {
        val inbound = InboundIapWindow(1_000L)
        // The listener has registered ownership before service dispatch starts.
        assertEquals(20_000L, inbound.waitMs(1_000L))
        assertTrue(inbound.listen(4_000L))
        assertEquals(9_000L, inbound.waitMs(12_000L))
        assertFalse(inbound.expire(12_000L))
        val timing = inbound.spoke(15_815L)
        assertEquals(InboundIapTiming(1_000L, 4_000L, 15_815L), timing)
        // An already queued spoken channel remains owned even if the speech timer fires.
        assertFalse(inbound.expire(21_000L))
        assertEquals(1_000L, inbound.waitMs(21_000L))
        assertNull(inbound.spoke(21_001L))
    }

    @Test
    fun expiredInboundNeverBlocksACompetingTimerOrAdmitsLateBytes() {
        val unopened = InboundIapWindow(0)
        assertNull(unopened.waitMs(20_000L))
        assertTrue(unopened.expire(20_000L))
        assertFalse(unopened.listen(20_001L))
        val silent = InboundIapWindow(100L)
        assertTrue(silent.listen(1_000L))
        assertEquals(1L, silent.waitMs(20_099L))
        // Even when a deadline callback is delayed by the service Handler,
        // elapsed time already makes the channel ineligible for both waits and dispatch.
        assertNull(silent.waitMs(20_100L))
        assertNull(silent.spoke(20_100L))
        assertTrue(silent.expire(20_101L))
        assertNull(silent.waitMs(20_102L))
        assertNull(silent.spoke(20_102L))
    }

    @Test
    fun previousDeadlineCannotCloseANewerHandshakePhase() {
        val outbound = IapHandshake(IapHandshake.Phase.CONNECTING)
        assertTrue(outbound.connected())
        assertFalse(outbound.expire(IapHandshake.Phase.CONNECTING))
        assertTrue(outbound.spoke())
        assertFalse(outbound.expire(IapHandshake.Phase.AWAITING_SPEECH))
        assertFalse(outbound.spoke())
    }

    @Test
    fun timeoutBeforeSocketCreationRevokesAdmissionBeforeAnotherDialStarts() {
        val slot = IapDialSlot<Any>()
        val old = Any()
        val next = Any()
        assertTrue(slot.reserve(old))
        val expired = slot.expire(old) { error("socket not created") }
        assertNotNull(expired)
        assertNull(expired!!.socket)
        assertFalse(slot.busy)
        assertTrue(slot.reserve(next))
        assertFalse(slot.attach(old, Any()))
        assertFalse(slot.release(old))
        assertNull(slot.expire(old) { true })
        val socket = Any()
        assertTrue(slot.attach(next, socket))
        assertTrue(slot.owns(next, socket))
    }

    @Test
    fun disconnectRevokesUnattachedDialWithoutAffectingNextOwner() {
        val slot = IapDialSlot<Any>()
        val old = Any()
        val next = Any()
        assertTrue(slot.reserve(old))
        slot.clear()
        assertTrue(slot.reserve(next))
        assertFalse(slot.attach(old, Any()))
        assertFalse(slot.release(old))
        assertNull(slot.expire(old) { true })
        val socket = Any()
        assertTrue(slot.attach(next, socket))
        assertTrue(slot.owns(next, socket))
    }

    @Test
    fun attachedTimeoutExpiresHandshakeAndLateConnectCannotClaimAnotherDial() {
        val slot = IapDialSlot<IapHandshake>()
        val old = Any()
        val socket = IapHandshake(IapHandshake.Phase.CONNECTING)
        assertTrue(slot.reserve(old))
        assertTrue(slot.attach(old, socket))
        val expired = slot.expire(old) { it.expire(IapHandshake.Phase.CONNECTING) }
        assertSame(socket, expired?.socket)
        assertFalse(socket.connected())
        assertFalse(slot.owns(old, socket))
        assertTrue(slot.reserve(Any()))
        assertFalse(slot.release(old))
    }

    @Test
    fun connectBeforeTimeoutPreservesAwaitingSpeechOwnership() {
        val slot = IapDialSlot<IapHandshake>()
        val owner = Any()
        val socket = IapHandshake(IapHandshake.Phase.CONNECTING)
        assertTrue(slot.reserve(owner))
        assertTrue(slot.attach(owner, socket))
        assertTrue(socket.connected())
        assertNull(slot.expire(owner) { it.expire(IapHandshake.Phase.CONNECTING) })
        assertTrue(slot.owns(owner, socket))
        assertTrue(socket.spoke())
        assertTrue(slot.release(owner))
        assertFalse(slot.busy)
    }

}
