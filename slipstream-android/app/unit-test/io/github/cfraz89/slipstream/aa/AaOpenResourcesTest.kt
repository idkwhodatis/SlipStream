package io.github.cfraz89.slipstream.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AaOpenResourcesTest {
    private class Lock {
        var held = false
        fun acquire() { held = true }
        fun release() { held = false }
    }

    @Test fun failedSecondLockFactoryReleasesFirstLock() {
        val resources = AaOpenResources()
        val wake = Lock()
        val failure = IllegalStateException("WiFi service unavailable")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            resources.opening {
                resources.acquire(wake, Lock::acquire, Lock::release)
                throw failure
            }
        })
        assertFalse(wake.held)
        assertTrue(resources.retired)
    }

    @Test fun partialAcquisitionReleasesBothResources() {
        val resources = AaOpenResources()
        val wake = Lock()
        val wifi = Lock()
        val failed = SecurityException("acquire failed")
        assertSame(failed, assertThrows(SecurityException::class.java) {
            resources.opening {
                resources.acquire(wake, Lock::acquire, Lock::release)
                resources.acquire(wifi, { it.acquire(); throw failed }, Lock::release)
            }
        })
        assertFalse(wake.held)
        assertFalse(wifi.held)
        assertTrue(resources.retired)
    }

    @Test fun optionalWifiFailureDoesNotAbortDialAndPartialLockStillRetires() {
        val resources = AaOpenResources()
        val wake = Lock()
        val wifi = Lock()
        var failures = 0
        var dialStarted = false
        resources.opening {
            resources.acquire(wake, Lock::acquire, Lock::release)
            resources.optional({
                resources.acquire(wifi, { it.acquire(); throw SecurityException("WiFi denied") }, Lock::release)
            }, { failures++ })
            dialStarted = true
        }
        assertEquals(1, failures)
        assertTrue(dialStarted)
        assertTrue(wake.held)
        resources.close()
        assertFalse(wake.held)
        assertFalse(wifi.held)
        assertTrue(resources.retired)
    }

    @Test fun dialStartFailureUnpublishesOwnerBeforeReleasingSurfacesAndLocks() {
        val resources = AaOpenResources()
        val events = mutableListOf<String>()
        val wake = Lock()
        val wifi = Lock()
        var published = false
        var surface = false
        val failure = IllegalThreadStateException("cannot start")
        assertSame(failure, assertThrows(IllegalThreadStateException::class.java) {
            resources.opening {
                resources.acquire(wake, Lock::acquire) { events += "wake"; it.release() }
                resources.acquire(wifi, Lock::acquire) { events += "wifi"; it.release() }
                resources.defer {
                    assertFalse(published)
                    surface = false
                    events += "surface"
                }
                surface = true
                resources.defer { events += "stop" }
                resources.defer { events += "interrupt" }
                resources.defer { published = false; events += "unpublish" }
                published = true
                assertTrue(surface)
                throw failure
            }
        })
        assertEquals(listOf("unpublish", "interrupt", "stop", "surface", "wifi", "wake"), events)
        assertFalse(published)
        assertFalse(surface)
        assertFalse(wifi.held)
        assertFalse(wake.held)
        assertTrue(resources.retired)
    }

    @Test fun cleanupFailuresKeepOnlyFailedStepsAndDoNotSkipOtherResources() {
        val resources = AaOpenResources()
        val events = mutableListOf<String>()
        var fail = true
        resources.defer { events += "releaseWake" }
        resources.defer { events += "releaseWiFi"; if (fail) error("WiFi release failed") }
        resources.defer { events += "stop"; if (fail) error("stop failed") }
        resources.defer { events += "cancel" }
        val error = assertThrows(IllegalStateException::class.java) { resources.close() }
        assertEquals("stop failed", error.message)
        assertEquals("WiFi release failed", error.suppressed.single().message)
        assertEquals(listOf("cancel", "stop", "releaseWiFi", "releaseWake"), events)
        assertFalse(resources.retired)
        fail = false
        resources.close()
        assertEquals(listOf("cancel", "stop", "releaseWiFi", "releaseWake", "stop", "releaseWiFi"), events)
        assertTrue(resources.retired)
        resources.close()
        assertEquals(6, events.size)
    }

    @Test fun rollbackFailureDoesNotHideOriginalStartupError() {
        val resources = AaOpenResources()
        val startFailure = IllegalThreadStateException("dial start")
        val cleanupFailure = IllegalStateException("cleanup")
        assertSame(startFailure, assertThrows(IllegalThreadStateException::class.java) {
            resources.opening {
                resources.defer { throw cleanupFailure }
                throw startFailure
            }
        })
        assertSame(cleanupFailure, startFailure.suppressed.single())
        assertFalse(resources.retired)
    }
}
