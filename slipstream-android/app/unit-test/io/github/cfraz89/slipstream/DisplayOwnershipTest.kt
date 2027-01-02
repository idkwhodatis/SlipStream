package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayOwnershipTest {
    @Test fun oldAttachmentCannotInjectIntoSameKeptDisplayAfterResume() {
        val epoch = DisplayEpoch()
        val first = epoch.attach()
        assertTrue(epoch.owns(first))
        val ran = mutableListOf<String>()
        val oldDensity = { if (epoch.owns(first)) ran += "old-density" }
        val oldKey = { if (epoch.owns(first)) ran += "old-key" }
        epoch.retire()
        assertFalse(epoch.owns(first))
        val next = epoch.attach()
        oldDensity()
        oldKey()
        if (epoch.owns(next)) ran += "new-density"
        assertEquals(listOf("new-density"), ran)
        assertFalse(epoch.owns(first))
        assertTrue(epoch.owns(next))
    }

    @Test fun dequeuedRepeatCannotRearmAfterCloseOrReplace() {
        val queued = mutableListOf<Runnable>()
        val events = mutableListOf<String>()
        var live = true
        val loop = RepeatLoop<String>(Any(), { task, _ -> queued.add(task) }, { queued.remove(it) }, 400L, { 110L })
        loop.start("old", { live }) { events.add("old") }
        val dequeued = queued.removeAt(0)
        live = false
        loop.stop()
        loop.start("new", { true }) { events.add("new") }
        dequeued.run() // a callback already dequeued on the main thread
        assertEquals(emptyList<String>(), events)
        assertEquals(1, queued.size)
        loop.stop("old") // releasing unrelated input must not stop the new repeat
        queued.removeAt(0).run()
        assertEquals(listOf("new"), events)
        assertEquals(1, queued.size)
        loop.stop("new")
        assertTrue(queued.isEmpty())
    }

    @Test fun invalidOwnerStopsRepeatWithoutWaitingForKeyUp() {
        val queued = mutableListOf<Runnable>()
        var valid = true
        var calls = 0
        val loop = RepeatLoop<String>(Any(), { task, _ -> queued.add(task) }, { queued.remove(it) }, 400L, { 110L })
        loop.start("next", { valid }) { calls++ }
        valid = false
        queued.removeAt(0).run()
        assertEquals(0, calls)
        assertTrue(queued.isEmpty())
    }
}
