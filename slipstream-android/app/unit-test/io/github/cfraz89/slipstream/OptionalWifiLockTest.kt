package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class OptionalWifiLockTest {
    private class Lock {
        var held = false
    }

    @Test fun failedSecondLockDoesNotLoseFirstOrPartiallyAcquiredSecond() {
        val errors = mutableListOf<String>()
        val onError: (String, RuntimeException) -> Unit = { name, _ -> errors += name }
        val first = Lock()
        val second = Lock()
        val held = listOf(first, second).mapNotNull { lock ->
            acquireOptionalWifiLock("wifi", { lock }, {
                it.held = true
                if (it === second) throw IllegalStateException()
            }, { it.held = false }, onError)
        }
        assertEquals(1, held.size)
        assertSame(first, held.single())
        assertEquals(true, first.held)
        assertEquals(false, second.held)
        assertEquals(listOf("wifi acquire"), errors)
    }

    @Test fun failingReleaseDoesNotPreventOtherLocksBeingReleased() {
        val errors = mutableListOf<String>()
        val lock = Lock().apply { held = true }
        releaseOptionalWifiLock("one", { throw SecurityException() }) { name, _ -> errors += name }
        releaseOptionalWifiLock("two", { lock.held = false }) { name, _ -> errors += name }
        assertEquals(false, lock.held)
        assertEquals(listOf("one release"), errors)
    }

    @Test fun creationFailureDoesNotCallAcquireOrRelease() {
        val lock = acquireOptionalWifiLock<Lock>("optional", { throw SecurityException() },
            { error("no lock created") }, { error("no lock created") }, { _, _ -> })
        assertNull(lock)
    }
}
