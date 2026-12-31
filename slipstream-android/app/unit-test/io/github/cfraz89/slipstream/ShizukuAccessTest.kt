package io.github.cfraz89.slipstream

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        ShizukuAccess.choose(app, true)
        assertTrue(ShizukuAccess.selected)
        assertFalse(ServerStarter.paired(app))
        assertTrue(app.getSharedPreferences("adb", 0).getBoolean("paired", false))
        assertNull(Server.current())
        assertNull(Server.get())
        assertFalse(ServerStarter.start(app))
        assertFalse(ServerStarter.keepAdb(app))
        assertFalse(ServerStarter.enableDebugging(app))
        ServerStarter.setPaired(app, false)
        ShizukuAccess.choose(app, false)
        assertFalse(ShizukuAccess.selected)
    }
}
