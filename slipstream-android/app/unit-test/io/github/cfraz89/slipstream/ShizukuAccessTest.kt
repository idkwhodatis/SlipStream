package io.github.cfraz89.slipstream

import android.app.Application
import android.os.Binder
import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ShizukuAccessTest {
    @Test
    fun noManagerDoesNotFallBackToAdbOrForgetPairing() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(ShizukuAccess.selected)
        ServerStarter.setPaired(app, true)
        assertTrue(ServerStarter.paired(app))
        var alive = true
        val adb = object : IBinder by Binder() {
            override fun isBinderAlive() = alive
        }
        try {
            ShizukuAccess.choose(app, true)
            assertTrue(ShizukuAccess.selected)
            assertEquals(ShizukuAccess.State.STOPPED, ShizukuAccess.state)
            // A late handover from an already running ADB server must not override the selection.
            Server.received(adb)
            assertFalse(ServerStarter.paired(app))
            assertTrue(app.getSharedPreferences("adb", 0).getBoolean("paired", false))
            assertNull(Server.current())
            assertNull(Server.get())
            assertFalse(ServerStarter.start(app))
            assertFalse(ServerStarter.keepAdb(app))
            assertFalse(ServerStarter.enableDebugging(app))
            assertFalse(ServerStarter.starting)
            ShizukuAccess.choose(app, false)
            assertFalse(ShizukuAccess.selected)
            assertTrue(ServerStarter.paired(app))
            assertSame(adb, Server.current()?.asBinder())
        } finally {
            // Robolectric reuses this SDK sandbox. Invalidate the fake service before the next suite.
            alive = false
            ServerStarter.setPaired(app, false)
            ShizukuAccess.choose(app, false)
            assertNull(Server.get())
        }
    }
}
