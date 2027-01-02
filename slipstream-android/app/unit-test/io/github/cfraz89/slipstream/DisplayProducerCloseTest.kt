package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayProducerCloseTest {
    @Test fun liveServerFailureDoesNotReleaseProducerLease() {
        val remoteFailure = IllegalStateException("transaction failed")
        val owner = Any()
        val lease = DisplayLease()
        assertTrue(lease.acquireLive(owner, 100L) {})
        val close = ProducerClose {
            confirmDisplayProducerClose({ throw remoteFailure }, { true }) { error("not dead") }
        }
        if (close.await(1000L)) lease.releaseLive(owner)
        assertFalse(close.await(null))
        assertTrue(lease.ownsLive(owner))
        assertFalse(lease.acquireLive(Any(), 100L) {})
    }

    @Test fun knownDeadServerOrSuccessfulTransactionAllowsRetirement() {
        val remoteFailure = IllegalStateException("server gone")
        var observed: Exception? = null
        val dead = ProducerClose {
            confirmDisplayProducerClose({ throw remoteFailure }, { false }) { observed = it }
        }
        assertTrue(dead.await(1000L))
        assertSame(remoteFailure, observed)
        val success = ProducerClose {
            confirmDisplayProducerClose({}, { error("no need to query liveness") }) { error("no failure") }
        }
        assertTrue(success.await(1000L))
    }

    @Test fun optionalPreviousAppLookupFailureIsNotADetachFailure() {
        val lookupFailed = SecurityException("can't read task")
        val warnings = mutableListOf<Exception>()
        var detached = false
        val left = detachRemembering<String>({ throw lookupFailed }, { warnings += it }) { detached = true }
        assertNull(left)
        assertTrue(detached)
        assertEquals(listOf(lookupFailed), warnings)
    }
}
