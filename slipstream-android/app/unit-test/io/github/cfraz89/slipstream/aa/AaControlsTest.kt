package io.github.cfraz89.slipstream.aa

import android.app.Application
import io.github.cfraz89.slipstream.Action
import io.github.cfraz89.slipstream.DevicePrefs
import io.github.cfraz89.slipstream.VehicleMicMode
import io.github.cfraz89.slipstream.aa.proto.Control
import io.github.cfraz89.slipstream.Input
import io.github.cfraz89.slipstream.PadSensitivity
import io.github.cfraz89.slipstream.Mappings
import io.github.cfraz89.slipstream.aa.proto.Input as Wire
import org.junit.Assert.assertEquals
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
class AaControlsTest {
    private val geometry = AaGeometry(AaPicture.of(1920, 720), 200)

    @Test
    fun autoKeepsTouchAndOnlyAnnouncesRotaryOnAnEquippedCar() {
        val detected = AaInputs.source(AaControls.AUTO.resolve(true), geometry)
        val legacy = AaInputs.source(AaControls.AUTO.resolve(false), geometry)
        assertTrue(detected.hasTouchscreen() && legacy.hasTouchscreen())
        assertEquals(1920, detected.touchscreen.width)
        assertEquals(1080, detected.touchscreen.height)
        assertTrue(65536 in detected.keycodesSupportedList)
        assertFalse(65536 in legacy.keycodesSupportedList)
        assertFalse(detected.hasTouchpad())
        assertTrue(listOf(4, 19, 20, 21, 22, 23).all { it in detected.keycodesSupportedList })
        val dial = AaInputs.source(AaControls.ROTARY.resolve(false), geometry)
        assertFalse(dial.hasTouchscreen())
        assertTrue(65536 in dial.keycodesSupportedList)
    }

    private fun wire(code: Int, down: Boolean, mode: AaControls = AaControls.HYBRID): Wire.InputReport? {
        val action = Mappings.direct.action(requireNotNull(Input.of(code)))
        val event = AaInputs.report(mode, action, down) ?: return null
        val msg = AapMessage(Channel.INPUT, Wire.MsgType.EVENT_VALUE, event.setTimestamp(1L).build())
        return msg.parse(Wire.InputReport.newBuilder()).build()
    }

    @Test
    fun aDetentProducesOneSignedRelativeEventAndNoKeyUp() {
        for ((code, expected) in listOf(65536 to -1, 65537 to 1)) {
            val report = requireNotNull(wire(code, true))
            assertFalse(report.hasKeyEvent())
            val delta = report.relativeEvent.dataList.single()
            assertEquals(65536, delta.keycode)
            assertEquals(expected, delta.delta)
            assertNull(wire(code, false))
            val fallback = requireNotNull(wire(code, true, AaControls.TOUCH))
            assertEquals(if (expected < 0) 19 else 20, fallback.keyEvent.keysList.single().keycode)
        }
    }

    @Test
    fun backSelectNudgesAndSwipesStayIndependentOfScroll() {
        val codes = listOf(4, 19, 20, 21, 22, 23)
        for ((code, expected) in codes.map { it to it } + (65538..65541).zip(19..22)) {
            for (down in listOf(true, false)) {
                val event = requireNotNull(wire(code, down))
                assertFalse(event.hasRelativeEvent())
                val key = event.keyEvent.keysList.single()
                assertEquals(expected, key.keycode)
                assertEquals(down, key.down)
            }
        }
        assertNull(AaInputs.button(65536, true))
        assertNull(AaInputs.button(65541, true))
    }

    @Test
    fun vehicleMicSettingPersistsByDeviceAndDefaultsToAuto() {
        val app = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:10:01:01"
        assertEquals(VehicleMicMode.AUTO, DevicePrefs.vehicleMic(app, address))
        assertEquals(VehicleMicMode.AUTO, VehicleMicMode.from("unknown"))
        DevicePrefs.setVehicleMic(app, address, VehicleMicMode.OFF)
        assertEquals(VehicleMicMode.OFF, DevicePrefs.vehicleMic(app, address.uppercase()))
        assertEquals(VehicleMicMode.AUTO, DevicePrefs.vehicleMic(app, "aa:bb:cc:10:01:02"))
        DevicePrefs.setVehicleMic(app, address, VehicleMicMode.SPEECH)
        assertEquals(VehicleMicMode.SPEECH, DevicePrefs.vehicleMic(app, address))
    }

    @Test
    fun voiceSessionUsesTheControlStatusField() {
        val start = Control.VoiceSessionNotification.parseFrom(byteArrayOf(8, 1))
        val end = Control.VoiceSessionNotification.parseFrom(byteArrayOf(8, 2))
        assertEquals(Control.VoiceSessionNotification.Status.START, start.status)
        assertEquals(Control.VoiceSessionNotification.Status.END, end.status)
    }

    @Test
    fun microphoneNeedsAFreshKeyAndHonorsTheAckWindow() {
        val grant = VoiceGrant()
        assertFalse(grant.consume(0))
        grant.press(100)
        assertTrue(grant.consume(101))
        assertFalse(grant.consume(102))
        grant.press(200)
        assertFalse(grant.consume(8_201))
        grant.press(10_000)
        grant.clear()
        assertFalse(grant.consume(10_100))
        val window = MicWindow(3, 1)
        assertTrue(window.reserve())
        window.ack(2, 1)
        assertFalse(window.reserve())
        window.ack(3, 1)
        assertTrue(window.reserve())
        val wire = micFrame(byteArrayOf(0x12, 0x34, 0x56), 2, 123)
        assertEquals(7, wire.channel)
        assertEquals(16, wire.size)
        assertEquals(12, AapMessage.getShort(wire.data, 2))
        assertEquals(123L, java.nio.ByteBuffer.wrap(wire.data).getLong(6))
        assertEquals(0x34, wire.data.last().toInt())
    }

    @Test
    fun voiceAndBackHaveIndependentPressAndReleaseInEveryMode() {
        for (mode in AaControls.entries) {
            val declared = AaInputs.source(mode, geometry).keycodesSupportedList
            for ((source, target) in listOf(231 to 84, 4 to 4)) {
                assertTrue(target in declared)
                for (down in listOf(true, false)) {
                    val key = requireNotNull(wire(source, down, mode)).keyEvent.keysList.single()
                    assertEquals(target, key.keycode)
                    assertEquals(down, key.down)
                }
            }
        }
    }

    @Test
    fun sensitivityIsLivePerDeviceAndNormalByDefault() {
        val app = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:11:00:01"
        assertEquals(24, DevicePrefs.sensitivity(app, address).threshold)
        DevicePrefs.setSensitivity(app, address, PadSensitivity.HIGH)
        assertEquals(12, DevicePrefs.sensitivity(app, address.uppercase()).threshold)
        assertEquals(24, DevicePrefs.sensitivity(app, "aa:bb:cc:11:00:02").threshold)
        DevicePrefs.setSensitivity(app, address, PadSensitivity.LOW)
        assertEquals(40, DevicePrefs.sensitivity(app, address).threshold)
    }

    @Test
    fun overridesArePerDeviceAndSwipeRemappingDoesNotChangeTiltOrBack() {
        val app = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:10:00:01"
        DevicePrefs.setAaControls(app, address, AaControls.ROTARY)
        assertEquals(AaControls.ROTARY, DevicePrefs.aaControls(app, address.uppercase()))
        assertEquals(AaControls.AUTO, DevicePrefs.aaControls(app, "aa:bb:cc:10:00:02"))
        assertEquals(AaControls.AUTO, AaControls.fromPreference("unknown"))
        val custom = Mappings.copyOf(Mappings.direct)
        Mappings.save(app, custom.copy(actions = custom.actions + (Input.SWIPE_LEFT to Action.BACK)))
        val saved = Mappings.custom(app).single { it.id == custom.id }
        assertEquals(Action.BACK, saved.action(Input.SWIPE_LEFT))
        assertEquals(Action.LEFT, saved.action(Input.LEFT))
        assertEquals(Action.BACK, saved.action(Input.BACK))
        assertEquals(Action.NEXT, saved.action(Input.DIAL_RIGHT))
        Mappings.delete(app, saved.id)
    }
}
