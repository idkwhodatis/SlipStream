package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class RelayContentTest {
    @Test
    fun onlyRealAaPictureSuccessfullySubmittedQualifiesOncePerProducer() {
        val content = RelayContent()
        assertEquals(1L, content.replace(false))
        assertNull(content.submitted(false, true)) // placeholder
        assertNull(content.submitted(true, true)) // Canvas notice or virtual display

        assertEquals(2L, content.replace(true))
        assertNull(content.submitted(false, true)) // placeholder before decoder
        assertNull(content.submitted(true, false)) // GL swap failed
        assertEquals(2L, content.submitted(true, true)) // retry with actual picture
        assertNull(content.submitted(true, true)) // steady display or redraw

        assertEquals(3L, content.replace(false))
        assertNull(content.submitted(true, true)) // notice after AA teardown
        assertEquals(4L, content.replace(true))
        assertNull(content.submitted(false, true))
        assertEquals(4L, content.submitted(true, true)) // reopened producer
    }

    @Test
    fun aaOnlyRetirementRevokesReadinessBeforeAReplacementSurface() {
        val changes = mutableListOf<Pair<Long, Boolean>>()
        val content = RelayContent { generation, ready -> changes += generation to ready }
        val old = content.replace(true)
        assertEquals(old, content.submitted(true, true))
        assertTrue(content.retire(old))
        assertNull(content.submitted(true, true)) // retained old image can still render
        assertFalse(content.retire(old))
        assertEquals(listOf(old to false, old to true, old + 1 to false), changes)

        // AA redials on the same encoder while the receiver still has the screen.
        val next = content.replace(true)
        assertFalse(content.retire(old)) // delayed retirement cannot revoke the new input
        assertEquals(next, content.submitted(true, true))
        assertEquals(listOf(next to false, next to true), changes.takeLast(2))
    }

    @Test
    fun retirementBeforeLateSwapPreventsOldProducerFromBeingReady() {
        val changes = mutableListOf<Pair<Long, Boolean>>()
        val content = RelayContent { generation, ready -> changes += generation to ready }
        val old = content.replace(true)
        // A GL swap may have been pending before the decoder ended; retirement ignores it
        // without waiting on EGL or forcing the retained picture to black.
        assertTrue(content.retire(old))
        assertNull(content.submitted(true, true))
        assertEquals(listOf(old to false, old + 1 to false), changes)
        val next = content.replace(true)
        assertEquals(next, content.submitted(true, true))
        assertFalse(content.retire(old))
        assertEquals(next to true, changes.last())
    }
}
