package io.github.cfraz89.slipstream

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PreviewReceiverTest {
    @Test fun previewTouchMustNotReachReplacementAttachmentWhilePreviewTokenStillLive() {
        val touches = mutableListOf<Long>()
        val service = Proxy.newProxyInstance(IDisplayService::class.java.classLoader, arrayOf(IDisplayService::class.java)) { _, method, args ->
            if (method.name == "touchOwned") {
                touches += args[0] as Long
                null
            } else error("Unexpected call: ${method.name}")
        } as IDisplayService
        val field = Shell::class.java.getDeclaredField("displayOwner").apply { isAccessible = true }
        val previous = field.get(Shell)
        try {
            field.set(Shell, Shell.DisplayOwner(service, 41L, 12))
            val touch = DeviceDisplay.touch(0, 0, 100, 100) { true }
            assertTrue(touch.touch(Touch.DOWN, 0, 10f, 10f))
            assertEquals(listOf(41L), touches)
            field.set(Shell, Shell.DisplayOwner(service, 42L, 12))
            // Even a stale callback receiving a new DOWN may not look up the replacement.
            assertFalse(touch.touch(Touch.DOWN, 0, 10f, 10f))
            assertFalse(touch.touch(Touch.UP, 0, 10f, 10f))
            assertEquals(listOf(41L), touches)
            val next = DeviceDisplay.touch(0, 0, 100, 100)
            assertFalse(next.touch(Touch.UP, 0, 10f, 10f))
            assertTrue(next.touch(Touch.DOWN, 0, 10f, 10f))
            assertTrue(next.touch(Touch.UP, 0, 10f, 10f))
            assertEquals(listOf(41L, 42L, 42L), touches)
        } finally {
            field.set(Shell, previous)
        }
    }
}
