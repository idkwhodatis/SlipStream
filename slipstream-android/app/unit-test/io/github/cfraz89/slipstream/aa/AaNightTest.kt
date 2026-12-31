package io.github.cfraz89.slipstream.aa

import android.app.Application
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import io.github.cfraz89.slipstream.aa.proto.Sensors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "night")
@LooperMode(LooperMode.Mode.PAUSED)
class AaNightTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val received = mutableListOf<Boolean>()
    private var current: Runnable? = null

    private fun subscribe(): Runnable =
        AaNight.subscribe(app, Handler(Looper.getMainLooper())) { night ->
            val event = nightMode(night)
            assertEquals(Channel.SENSOR, event.channel)
            assertEquals(Sensors.SensorsMsgType.SENSOR_EVENT_VALUE, event.type)
            received += event.parse(Sensors.SensorBatch.newBuilder()).build().nightModeList.single().isNightMode
        }.also { current = it }

    private fun phone(night: Boolean) {
        val config = Configuration(app.resources.configuration)
        val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
        app.onConfigurationChanged(config)
    }

    private fun checkEvents(vararg expected: Boolean) {
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(expected.toList(), received)
    }

    @After
    fun cleanUp() {
        current?.run()
        AaNight.vehicle(null)
    }

    @Test
    fun sendsCurrentPhoneModeThenOnlyChanges() {
        subscribe()
        checkEvents(true)
        phone(true)
        phone(false)
        phone(false)
        phone(true)
        checkEvents(true, false, true)
    }

    @Test
    fun vehicleDayOverridesPhoneNightAndReleaseUsesLatestPhoneMode() {
        AaNight.vehicle(false)
        subscribe()
        checkEvents(false)
        AaNight.vehicle(true)
        phone(false)
        checkEvents(false, true)
        AaNight.vehicle(null)
        checkEvents(false, true, false)
    }

    @Test
    fun refreshRepeatsVehicleDayOnceAndRespectsSubscriptionLifetime() {
        AaNight.vehicle(false)
        subscribe()
        checkEvents(false)
        AaNight.refresh()
        AaNight.vehicle(false)
        checkEvents(false, false)
        AaNight.refresh()
        current?.run()
        checkEvents(false, false)
    }

    @Test
    fun replacementGetsInitialStateAndOldCallbacksCannotReachIt() {
        val old = subscribe()
        checkEvents(true)
        AaNight.vehicle(false)
        val replacement = subscribe()
        old.run()
        checkEvents(true, false)
        AaNight.vehicle(true)
        checkEvents(true, false, true)
        AaNight.vehicle(false)
        replacement.run()
        phone(true)
        AaNight.vehicle(null)
        checkEvents(true, false, true)
    }
}
