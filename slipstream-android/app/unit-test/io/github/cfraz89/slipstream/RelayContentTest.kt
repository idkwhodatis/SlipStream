package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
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
}
