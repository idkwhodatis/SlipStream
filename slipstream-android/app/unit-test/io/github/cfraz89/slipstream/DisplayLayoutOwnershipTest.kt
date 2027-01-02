package io.github.cfraz89.slipstream

import android.app.Application
import android.content.ComponentName
import android.graphics.Rect
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DisplayLayoutOwnershipTest {
    @Test fun staleObserverCannotReplaceNewLayoutOrConsumeItsProcessMarker() {
        val calls = mutableListOf<Pair<String, Long>>()
        val service = Proxy.newProxyInstance(IDisplayService::class.java.classLoader, arrayOf(IDisplayService::class.java)) { _, method, args ->
            when (method.name) {
                "setAppsOwned", "appEndedOwned" -> {
                    calls += method.name to (args[0] as Long)
                    if (method.name == "appEndedOwned") true else null
                }
                else -> error("Unexpected call: ${method.name}")
            }
        } as IDisplayService
        val ownerField = Shell::class.java.getDeclaredField("displayOwner").apply { isAccessible = true }
        val restore = ownerField.get(Shell)
        val first = Shell.DisplayOwner(service, 41L, 12)
        val next = Shell.DisplayOwner(service, 42L, 12)
        val home = ComponentName("test.app", "test.app.Home")
        try {
            ownerField.set(Shell, first)
            Shell.setApps(Rect(1, 2, 90, 90), home, owner = first)
            assertTrue(Shell.appEnded(first))
            ownerField.set(Shell, next)
            Shell.setApps(Rect(0, 0, 1, 1), home, owner = first)
            assertFalse(Shell.appEnded(first))
            Shell.setApps(Rect(10, 20, 100, 100), home, owner = next)
            assertTrue(Shell.appEnded(next))
            assertEquals(listOf("setAppsOwned" to 41L, "appEndedOwned" to 41L,
                "setAppsOwned" to 42L, "appEndedOwned" to 42L), calls)
        } finally {
            ownerField.set(Shell, restore)
        }
    }

    @Test fun queuedOldLayoutIsIgnoredEvenBeforeRetirementResetRuns() {
        val epoch = DisplayEpoch()
        val layout = AttachmentLayout()
        val first = epoch.attach()
        val oldBounds = ImmersiveApps(setOf("old"), Rect(0, 0, 123, 456), "home")
        assertTrue(layout.densities(first, first, mapOf("old" to 220)))
        assertTrue(layout.immersive(first, first, oldBounds))
        epoch.retire()
        val next = epoch.attach()
        // First callback after the resume is a queued write from the old attachment.
        assertFalse(layout.immersive(epoch.current(), first, oldBounds))
        assertTrue(layout.empty)
        val nextBounds = ImmersiveApps(setOf("new"), Rect(0, 0, 456, 123), "home")
        assertTrue(layout.immersive(epoch.current(), next, nextBounds))
        assertTrue(layout.densities(epoch.current(), next, mapOf("new" to 300)))
        assertFalse(layout.densities(epoch.current(), first, mapOf("old" to 200)))
        // A delayed cleanup adopts the *current* epoch, not the retired one.
        layout.adopt(epoch.current())
        assertEquals(nextBounds, layout.immersive)
        assertEquals(mapOf("new" to 300), layout.densities)
        epoch.retire()
        layout.adopt(epoch.current())
        assertNull(layout.immersive)
        assertTrue(layout.empty)
        assertFalse(layout.densities(epoch.current(), 0L, mapOf("invalid" to 200)))
    }
}
