package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Test

class HeldKeyTest {
    @Test fun duplicateDownsPreserveOriginalPressAndDoNotConsumeLongPress() {
        val key = HeldKey(100L, 2)
        assertEquals(1, key.repeat())
        assertEquals(2, key.repeat())
        assertEquals(HeldKey.Repeat(3, true), key.timedRepeat())
        assertEquals(4, key.repeat())
        assertEquals(HeldKey.Repeat(5, false), key.timedRepeat())
        assertEquals(100L, key.at)
        assertEquals(2, key.meta)
    }
}
