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
    fun admissionReclaimsElapsedReservationsBeforeCountingSlots() {
        val first = InboundIapWindow(0)
        val second = InboundIapWindow(100L)
        assertTrue(second.listen(200L))
        val unrelated = InboundIapWindow(0)
        val channels = linkedMapOf("device/a" to first, "device/b" to second, "other/a" to unrelated)
        val matches: (String) -> Boolean = { it.startsWith("device/") }

        // The Handler has not delivered either timeout yet, e.g. after deep sleep.
        val closing = reclaimInboundSlots(channels, 25_000L, false, matches) { it }
        assertEquals(listOf("device/a", "device/b"), closing)
        assertEquals(0, channels.keys.count(matches))
        assertEquals(IapHandshake.Phase.EXPIRED, first.handshake.phase)
        assertEquals(IapHandshake.Phase.EXPIRED, second.handshake.phase)
        assertNull(second.spoke(25_001L))
        assertFalse(first.listen(25_001L))
        // A stale timer cannot act on a new reservation; other devices remain unaffected.
        val fresh = InboundIapWindow(25_000L)
        channels["device/c"] = fresh
        assertFalse(first.expire(25_002L))
        assertTrue(fresh.listen(25_002L))
        assertNotNull(fresh.spoke(25_003L))
        assertSame(unrelated, channels["other/a"])
    }

    @Test
    fun activeSessionKeepsSpokenOwnerAndStartedSpareButNeverExpiredUnstartedSocket() {
        val owner = InboundIapWindow(0)
        assertTrue(owner.listen(500L))
        assertNotNull(owner.spoke(501L))
        val spare = InboundIapWindow(0)
        assertTrue(spare.listen(200L))
        val unstarted = InboundIapWindow(0)
        val channels = linkedMapOf("owner" to owner, "spare" to spare, "unstarted" to unstarted)
        assertEquals(listOf("unstarted"), reclaimInboundSlots(channels, 25_000L, true, { true }) { it })
        assertEquals(setOf("owner", "spare"), channels.keys)
        assertNull(spare.spoke(25_002L))
        assertTrue(spare.expire(25_003L)) // its ordinary timeout parks it
        assertTrue(reclaimInboundSlots(channels, 25_004L, true, { true }) { it }.isEmpty())
        assertEquals(listOf("spare"), reclaimInboundSlots(channels, 25_005L, false, { true }) { it })
        assertSame(owner, channels["owner"])
    }

    @Test
    fun speculativeWifiHasOneDeadlineEvenWithRepeatedInboundWindows() {
        val wifi = EarlyWifiWindow(0, 20_000L, InboundIapWindow.WAIT_MS)
        assertEquals(20_000L, wifi.waitMs(0, null))
        val first = InboundIapWindow(19_000L)
        assertEquals(19_000L, wifi.waitMs(20_000L, first.waitMs(20_000L)))
        val second = InboundIapWindow(38_000L)
        assertEquals(1_000L, wifi.waitMs(39_000L, second.waitMs(39_000L)))
        val third = InboundIapWindow(39_500L)
        // No new grace for the next inbound, even though its own lease remains valid.
        assertNull(wifi.waitMs(40_000L, third.waitMs(40_000L)))
        assertNotNull(third.waitMs(40_000L))
        assertNull(wifi.waitMs(100_000L, third.waitMs(100_000L)))
    }

    @Test
    fun speculativeWifiExpiresOnLinkLossOrEarlyInboundEndWithoutResettingBudget() {
        val wifi = EarlyWifiWindow(1_000L, 20_000L, InboundIapWindow.WAIT_MS)
        wifi.unlinked(2_000L, 6_000L)
        assertEquals(6_000L, wifi.waitMs(2_000L, null))
        wifi.unlinked(7_000L, 6_000L)
        assertEquals(1_000L, wifi.waitMs(7_000L, null))
        assertEquals(500L, wifi.waitMs(8_000L, 500L))
        assertNull(wifi.waitMs(8_200L, null))
    }

    @Test
    fun promotionKeepsUnclaimedWifiBoundedEvenIfNativeNegotiationStalls() {
        val wifi = EarlyWifiWindow(0, 20_000L, InboundIapWindow.WAIT_MS)
        wifi.promote(38_000L, 1_000L)
        // The iAP first byte arrived, but the session has not called AccessoryWifi.join.
        assertEquals(2_000L, wifi.waitMs(38_000L, null))
        wifi.unlinked(38_100L, 1L)
        assertEquals(1_500L, wifi.waitMs(38_500L, null))
        assertNull(wifi.waitMs(40_000L, null))
        assertNull(wifi.waitMs(65_000L, null))
        // A delayed first-byte callback cannot resurrect speculation.
        val expired = EarlyWifiWindow(0, 20_000L, InboundIapWindow.WAIT_MS)
        expired.promote(41_000L, 1_000L)
        assertNull(expired.waitMs(41_000L, null))
    }

    @Test
    fun genuineRelinkCanRetryButDuplicatesAndSuccessiveRelinksCannotResetBudget() {
        val wifi = EarlyWifiWindow(0, 20_000L, InboundIapWindow.WAIT_MS)
        assertFalse(wifi.relink(1_000L, null))
        wifi.unlinked(2_000L, 6_000L)
        assertTrue(wifi.relink(5_000L, null))
        // Restoring the initial soft deadline does not renew the original lease.
        assertEquals(15_000L, wifi.waitMs(5_000L, null))
        assertFalse(wifi.relink(5_100L, null))
        wifi.unlinked(9_000L, 6_000L)
        assertFalse(wifi.relink(12_000L, null))
        assertEquals(8_000L, wifi.waitMs(12_000L, null))
        assertNull(wifi.waitMs(40_000L, 20_000L))
    }

    @Test
    fun relinkAfterShortenedDeadlineCannotReviveSpeculativeWifi() {
        val wifi = EarlyWifiWindow(0, 20_000L, InboundIapWindow.WAIT_MS)
        wifi.unlinked(2_000L, 6_000L)
        assertFalse(wifi.relink(8_001L, null))
        assertNull(wifi.waitMs(8_001L, null))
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
    fun manualSelectionRevokesOtherReservationEvenBeforeSocketCreation() {
        val slot = IapDialSlot<Any>()
        val old = Any()
        val next = Any()
        assertTrue(slot.reserve(old, "AA"))
        assertNotNull(slot.revokeOther("BB"))
        assertTrue(slot.reserve(next, "BB"))
        assertFalse(slot.attach(old, Any()))
        assertFalse(slot.release(old))
        assertNull(slot.expire(old) { true })
        val socket = Any()
        assertTrue(slot.attach(next, socket))
        assertTrue(slot.owns(next, socket))
        assertNull(slot.revokeOther("bb"))
        assertTrue(slot.owns(next, socket))
        assertNull(slot.revokeAddress("AA"))
        assertTrue(slot.owns(next, socket))
        assertSame(socket, slot.revokeOther("CC")?.socket)
        assertFalse(slot.owns(next, socket))
    }

    @Test
    fun manualTargetDisallowsCompetitorsOnlyForOneElapsedWindow() {
        val target = ManualIapTarget("AA", 60_000L)
        assertTrue(target.permits("aa", 1L))
        assertFalse(target.permits("BB", 59_999L))
        assertTrue(target.permits("BB", 60_000L))
        assertFalse(target.active(60_001L))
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


    @Test
    fun repeatedManualSelectionCannotBeReleasedByOldTimeout() {
        val slot = ManualIapSelection()
        val first = slot.select("AA", 60_000L)
        val second = slot.select("AA", 60_000L)
        // Same address and even the same rounded deadline, but a different attempt.
        assertFalse(slot.clear(first))
        assertSame(second, slot.current)
        assertFalse(slot.current!!.permits("BB", 1L))
        assertTrue(slot.clear(second))
        assertNull(slot.current)
    }

    @Test
    fun terminalManualFailureReleasesOtherDeviceBeforeDeadline() {
        val slot = ManualIapSelection()
        val first = slot.select("AA", 60_000L)
        assertFalse(slot.current!!.permits("BB", 15_000L))
        assertTrue(slot.clear(first))
        assertTrue(slot.current?.permits("BB", 15_000L) != false)
        val next = slot.select("BB", 75_000L)
        assertFalse(slot.clear(first))
        assertSame(next, slot.current)
    }

    @Test
    fun supersededAclRenewalCannotDispatchAfterShellBinding() {
        val first = IapRenewalPermit()
        val next = IapRenewalPermit()
        // Old thread is waiting for the shell service to become available.
        first.revoke()
        assertFalse(first.admitDrop(allowed = true))
        first.linkDropped()
        assertFalse(first.admitRestore(allowed = true))
        assertFalse(first.dropAdmitted)
        assertTrue(next.admitDrop(allowed = true))
        assertTrue(next.dropAdmitted)
        next.linkDropped()
        assertTrue(next.admitRestore(allowed = true))
        assertFalse(next.admitRestore(allowed = true))
    }

    @Test
    fun acceptedOrDialledChannelPreventsAclCycleAtDispatch() {
        val slot = IapDialSlot<Any>()
        val permit = IapRenewalPermit()
        val outbound = Any()
        assertTrue(slot.reserve(outbound, "AA"))
        assertTrue(slot.busyFor("aa"))
        assertFalse(slot.busyFor("BB"))
        // The outbound acquired its reservation while the reset was waiting;
        // the shell guard checks this at admission, even before socket creation.
        assertFalse(permit.admitDrop(allowed = !slot.busyFor("AA")))
        assertTrue(slot.release(outbound))
        // A session or inbound arrived after that; still no ACL operation.
        assertFalse(permit.admitDrop(allowed = false))
        permit.linkDropped()
        assertFalse(permit.admitRestore(allowed = false))
        assertFalse(permit.dropAdmitted)
    }

    @Test
    fun revokedIssuedDropRemainsKnownForShutdownButCannotRestoreAsNewOwner() {
        val permit = IapRenewalPermit()
        assertTrue(permit.admitDrop(allowed = true))
        permit.revoke()
        permit.linkDropped()
        assertTrue(permit.dropAdmitted)
        assertFalse(permit.admitRestore(allowed = true))
    }

    @Test
    fun spontaneousUnlinkBeforeDropDispatchOnlyAllowsRestore() {
        val permit = IapRenewalPermit()
        permit.linkDropped()
        assertFalse(permit.admitDrop(allowed = true))
        assertTrue(permit.admitRestore(allowed = true))
    }

    @Test
    fun renewalAdmissionExpiresEvenBeforeHandlerProcessesTimeout() {
        var now = 0L
        val lateDrop = IapRenewalPermit(30L) { now }
        val lateRestore = IapRenewalPermit(30L) { now }
        assertTrue(lateRestore.admitDrop(true))
        lateRestore.linkDropped()
        now = 30L
        assertFalse(lateDrop.admitDrop(true))
        assertFalse(lateRestore.admitRestore(true))
        assertTrue(lateRestore.dropAdmitted)
    }

}
