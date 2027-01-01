package io.github.cfraz89.slipstream.aa

import io.github.cfraz89.slipstream.ScreenStream.Companion.DENSITY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class AaProjectionTest {
    @Test
    fun acceptedSocketsCannotLoopWithoutDecodedProgress() {
        val retry = AaRedial()
        repeat(4) { retry.ended(100, false, 5) }
        assertEquals(24_105L, retry.due)
        retry.ended(100, false, 5)
        assertEquals(Long.MAX_VALUE, retry.due)
        retry.resume()
        assertEquals(0L, retry.due)
        retry.ended(100, false, 5)
        retry.ended(200, true, 50)
        assertEquals(2250L, retry.due)
    }

    @Test
    fun slowVersionExchangeGetsOnlyOneFreshSocket() {
        val startup = AaStartup()
        assertEquals(AaStartup.Action.WAIT, startup.silence(9_000, false))
        assertEquals(AaStartup.Action.CHECK_PHONE, startup.silence(12_068, false))
        assertEquals(AaStartup.Action.WAIT, startup.silence(29_999, false))
        assertEquals(AaStartup.Action.REDIAL, startup.silence(30_000, false))
        startup.connected()
        assertEquals(AaStartup.Action.CHECK_SERVER, startup.silence(12_000, false))
        assertEquals(AaStartup.Action.WAIT, startup.silence(120_000, false))
        startup.reset()
        assertEquals(AaStartup.Action.CHECK_PHONE, startup.silence(12_000, false))
    }

    @Test
    fun lockedPhonePreservesThePendingExchange() {
        val startup = AaStartup()
        assertEquals(AaStartup.Action.CHECK_PHONE, startup.silence(12_000, true))
        assertEquals(AaStartup.Action.WAIT, startup.silence(60_000, true))
        assertEquals(AaStartup.Action.WAIT, startup.silence(80_000, false))
        assertEquals(AaStartup.Action.REDIAL, startup.silence(90_000, false))
    }

    @Test
    fun reopensOnlyWhenTheFrameChanges() {
        val wide = AaProjection(1920, 720, AaResolution.AUTO, DENSITY)
        assertFalse(wide.needsResolution(AaResolution.FULL_HD))
        assertTrue(wide.needsResolution(AaResolution.HD))
        val small = AaProjection(1280, 480, AaResolution.HD, DENSITY)
        assertFalse(small.needsResolution(AaResolution.AUTO))
        assertTrue(small.needsResolution(AaResolution.FULL_HD))
        val forced = AaProjection(1920, 720, AaResolution.HD, DENSITY)
        assertTrue(forced.needsResolution(AaResolution.AUTO))
        assertEquals(480, forced.geometry.picture.height)
    }

    @Test
    fun cancelledProjectionCannotOpenInputOnTheNextConnection() {
        var opened = 0
        val old = AaProjection(1920, 720, AaResolution.AUTO, DENSITY) { opened++; 42L }
        assertEquals(42L, old.openVehicleMic(1))
        old.cancel()
        assertEquals(0L, old.openVehicleMic(2))
        assertEquals(1, opened)
    }

    @Test
    fun oldDialCannotChangeTheNewSessionAfterReopen() {
        val old = AaProjection(1920, 720, AaResolution.HD, DENSITY)
        val connecting = CountDownLatch(1)
        val connected = CountDownLatch(1)
        val accepted = AtomicBoolean(true)
        var width = 0
        val dialler = thread(isDaemon = true) {
            connecting.countDown()
            if (connected.await(5, TimeUnit.SECONDS)) {
                accepted.set(old.whileOpen { width = old.geometry.frameWidth })
            }
        }
        assertTrue(connecting.await(5, TimeUnit.SECONDS))
        old.cancel()
        val current = AaProjection(1920, 720, AaResolution.AUTO, DENSITY)
        assertTrue(current.whileOpen { width = current.geometry.frameWidth })
        connected.countDown()
        dialler.join(5_000)
        assertFalse(dialler.isAlive)
        assertFalse(accepted.get())
        assertEquals(1920, width)
        assertFalse(old.whileOpen { error("stale failure notice") })
    }
}
