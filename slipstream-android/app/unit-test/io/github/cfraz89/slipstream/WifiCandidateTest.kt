package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiCandidateTest {
    @Test fun oldCapabilitiesCannotBeCombinedWithNewLink() {
        val candidate = WifiCandidate<Int, String, String>()
        candidate.available(1)
        candidate.capabilities(1, "one")
        candidate.available(2)
        candidate.link(2, "link2")
        candidate.capabilities(1, "stale")
        assertNull(candidate.ready())
        candidate.capabilities(2, "two")
        assertEquals(2, candidate.ready()!!.network)
        assertEquals("two", candidate.ready()!!.caps)
        assertEquals("link2", candidate.ready()!!.link)
    }

    @Test fun lossInvalidatesPendingShellVerificationEvenWhenTheHandleReturns() {
        val candidate = WifiCandidate<Int, String, String>()
        candidate.available(1)
        candidate.link(1, "link")
        candidate.capabilities(1, "caps")
        val old = candidate.ready()!!
        candidate.lost(1)
        assertNull(candidate.ready())
        candidate.available(1)
        candidate.link(1, "link")
        candidate.capabilities(1, "caps")
        assertTrue(old.generation != candidate.ready()!!.generation)
        assertNull(candidate.verified(old) { it == 1 })
        val current = candidate.ready()!!
        assertNull(candidate.verified(current) { it == 2 })
        assertEquals(current, candidate.verified(current) { it == 1 })
        candidate.lost(2)
        assertEquals(1, candidate.ready()!!.network)
    }

    @Test fun bindMustSucceedAndNameTheExactNetwork() {
        assertFalse(bindVerified(1, { false }) { 1 })
        assertFalse(bindVerified(1, { true }) { 2 })
        assertFalse(bindVerified(1, { true }) { null })
        assertTrue(bindVerified(1, { true }) { 1 })
    }

    @Test fun ssidRedactionIsNotAMismatchButVisibleWrongSsidIs() {
        assertTrue(wifiSsidMatches(null, "car"))
        assertTrue(wifiSsidMatches("<unknown ssid>", "car"))
        assertTrue(wifiSsidMatches("\"car\"", "car"))
        assertFalse(wifiSsidMatches("\"car-other\"", "car"))
    }
}
