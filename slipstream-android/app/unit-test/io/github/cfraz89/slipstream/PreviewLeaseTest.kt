package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class PreviewLeaseTest {
    @Test fun liveRevokesOpeningPreviewAndWaitsForItsPhysicalRetirement() {
        val lease = DisplayLease()
        val preview = checkNotNull(lease.beginPreview())
        val live = Any()
        val requested = CountDownLatch(1)
        val acquired = AtomicBoolean()
        val worker = thread(isDaemon = true) {
            acquired.set(lease.acquireLive(live, 2_000L) {
                assertTrue(it === preview)
                requested.countDown()
            })
        }
        try {
            assertTrue(requested.await(1, TimeUnit.SECONDS))
            assertFalse(lease.owns(preview))
            assertTrue(lease.liveOccupied)
            assertFalse(acquired.get())
            assertNull(lease.beginPreview())
            lease.retirePreview(preview)
            worker.join(2_000L)
            assertFalse(worker.isAlive)
            assertTrue(acquired.get())
            assertNull(lease.beginPreview())
            assertFalse(lease.releaseLive(Any()))
            assertTrue(lease.releaseLive(live))
            val next = checkNotNull(lease.beginPreview())
            lease.retirePreview(preview)
            assertTrue(lease.owns(next))
        } finally {
            lease.retirePreview(preview)
            worker.join(2_000L)
        }
    }

    @Test fun timedOutLiveClaimCannotStealAnUnretiredPreview() {
        val lease = DisplayLease()
        val preview = checkNotNull(lease.beginPreview())
        assertFalse(lease.acquireLive(Any(), 0L) {})
        assertFalse(lease.liveOccupied)
        assertFalse(lease.owns(preview))
        assertNull(lease.beginPreview())
        lease.retirePreview(preview)
        val live = Any()
        assertTrue(lease.acquireLive(live, 0L) { error("No preview to retire") })
        assertTrue(lease.ownsLive(live))
        assertFalse(lease.acquireLive(Any(), 0L) { error("Must not steal live") })
        assertTrue(lease.releaseLive(live))
    }

    @Test fun socketChangeRequiresFreshPointerDownNotOldMoveOrUp() {
        val old = Any()
        val new = Any()
        var socket = old
        val sent = mutableListOf<Pair<Any, Int>>()
        val route = CapturedTouches({ _, _ -> socket }, { it === socket }) { owner, action, _, _, _ ->
            sent += owner to action
            true
        }
        assertTrue(route.touch(Touch.DOWN, 0, 1f, 1f))
        socket = new
        assertFalse(route.touch(Touch.MOVE, 0, 2f, 2f))
        assertFalse(route.touch(Touch.UP, 0, 3f, 3f))
        assertEquals(listOf(old to Touch.DOWN), sent)
        assertTrue(route.touch(Touch.DOWN, 0, 4f, 4f))
        assertTrue(route.touch(Touch.UP, 0, 4f, 4f))
        assertEquals(listOf(old to Touch.DOWN, new to Touch.DOWN, new to Touch.UP), sent)
    }

    @Test fun failedDownDoesNotLeaveAPointerForAnUnrelatedRelease() {
        var fail = true
        val owner = Any()
        val sent = mutableListOf<Int>()
        val route = CapturedTouches({ _, _ -> owner }, { true }) { _, action, _, _, _ ->
            sent += action
            !fail
        }
        assertFalse(route.touch(Touch.DOWN, 3, 0f, 0f))
        fail = false
        assertFalse(route.touch(Touch.UP, 3, 0f, 0f))
        assertEquals(listOf(Touch.DOWN), sent)
    }
}
