package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PreviewRetirementTest {
    @Test fun stalledRetirementDoesNotBlockCommandWorkerOrReleaseLease() {
        val lease = DisplayLease()
        val preview = checkNotNull(lease.beginPreview())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val worker = Executors.newSingleThreadExecutor()
        val retirement = PreviewRetirement {
            calls.incrementAndGet()
            entered.countDown()
            release.await()
            lease.retirePreview(preview)
            true
        }
        try {
            worker.submit { retirement.request() }.get(1, TimeUnit.SECONDS)
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(lease.acquireLive(Any(), 10L) { retirement.request() })
            repeat(5) { worker.submit { retirement.request() }.get(1, TimeUnit.SECONDS) }
            assertEquals(1, calls.get())
            assertNull(lease.beginPreview())
            release.countDown()
            val live = Any()
            assertTrue(lease.acquireLive(live, 1000L) { retirement.request() })
            assertTrue(lease.ownsLive(live))
            assertEquals(1, calls.get())
            assertTrue(lease.releaseLive(live))
            checkNotNull(lease.beginPreview())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
