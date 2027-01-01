package io.github.cfraz89.slipstream

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ServerProtocolTest {
    @Test
    fun oldShellTokenIsReplacedOnceForNewProtocol() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("server", 0)
        prefs.edit().putString("token", "old").putInt("protocol", 68).commit()
        val next = Server.token(context)
        assertNotEquals("old", next)
        assertEquals(Server.PROTOCOL_VERSION, prefs.getInt("protocol", 0))
        assertEquals(next, Server.token(context))
    }
}
