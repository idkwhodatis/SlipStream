package io.github.cfraz89.slipstream.aa

import android.app.Application
import android.os.Handler
import android.os.Looper
import io.github.cfraz89.slipstream.Action
import io.github.cfraz89.slipstream.ActionEdges
import io.github.cfraz89.slipstream.DevicePrefs
import io.github.cfraz89.slipstream.DeviceIdentity
import io.github.cfraz89.slipstream.VehicleMicMode
import io.github.cfraz89.slipstream.aa.proto.Control
import io.github.cfraz89.slipstream.aa.proto.Media
import io.github.cfraz89.slipstream.Input
import io.github.cfraz89.slipstream.PadSensitivity
import io.github.cfraz89.slipstream.Scheme
import io.github.cfraz89.slipstream.Schemes
import io.github.cfraz89.slipstream.Profiles
import io.github.cfraz89.slipstream.launcher.Gesture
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

    @Test
    fun padDiagnosticOnlyAddsActualNavigationCapability() {
        val withPad = AaGeometry(geometry.picture, geometry.density, 237 to 355)
        val candidate = AaInputs.source(AaControls.PAD, withPad)
        val baseline = AaInputs.source(AaControls.ROTARY, withPad)
        assertTrue(candidate.hasTouchpad())
        assertEquals(237, candidate.touchpad.width)
        assertEquals(355, candidate.touchpad.height)
        assertTrue(candidate.touchpad.uiNavigation)
        assertFalse(candidate.touchpad.uiAbsolute)
        assertFalse(candidate.touchpad.tapAsSelect)
        assertEquals(baseline, candidate.toBuilder().clearTouchpad().build())
        assertEquals(AaInputs.source(AaControls.ROTARY, geometry), AaInputs.source(AaControls.PAD, geometry))
        for (code in listOf(65536, 65537, 65538, 65539, 65540, 65541, 19, 20, 21, 22, 23)) {
            for (down in listOf(true, false)) {
                assertEquals(wire(code, down, AaControls.ROTARY), wire(code, down, AaControls.PAD))
            }
        }
    }

    private fun wire(
        code: Int,
        down: Boolean,
        mode: AaControls = AaControls.HYBRID,
        mapping: Scheme = Scheme.DPAD,
    ): Wire.InputReport? {
        val action = mapping.action(requireNotNull(Input.of(code)))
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
    fun eachSwipeMatchesOneWheelDetentIncludingTheTouchOnlyFallback() {
        val directions = listOf(
            Input.SWIPE_UP to Input.DIAL_LEFT,
            Input.SWIPE_LEFT to Input.DIAL_LEFT,
            Input.SWIPE_DOWN to Input.DIAL_RIGHT,
            Input.SWIPE_RIGHT to Input.DIAL_RIGHT,
        )
        for ((swipe, dial) in directions) {
            for (mode in listOf(AaControls.HYBRID, AaControls.ROTARY, AaControls.TOUCH)) {
                assertEquals(requireNotNull(wire(dial.code, true, mode)), wire(swipe.code, true, mode))
                assertEquals(wire(dial.code, false, mode), wire(swipe.code, false, mode))
            }
        }
    }

    @Test
    fun mercedesSwipesUseFourDirectionsWhileDialStaysRelative() {
        val directions = listOf(
            Input.SWIPE_UP to 19, Input.SWIPE_DOWN to 20,
            Input.SWIPE_LEFT to 21, Input.SWIPE_RIGHT to 22,
        )
        for (mode in AaControls.entries) {
            for ((swipe, target) in directions) {
                for (down in listOf(true, false)) {
                    val report = requireNotNull(wire(swipe.code, down, mode, Scheme.MERCEDES))
                    assertFalse(report.hasRelativeEvent())
                    val key = report.keyEvent.keysList.single()
                    assertEquals(target, key.keycode)
                    assertEquals(down, key.down)
                }
            }
        }
        for (dial in listOf(Input.DIAL_LEFT, Input.DIAL_RIGHT)) {
            for (down in listOf(true, false)) {
                assertEquals(wire(dial.code, down, AaControls.PAD),
                    wire(dial.code, down, AaControls.PAD, Scheme.MERCEDES))
            }
        }
    }

    @Test
    fun consumerMediaKeysUseDiscreteEdgesInAllModes() {
        for (code in listOf(85, 87, 88, 126, 127)) {
            for (down in listOf(true, false)) {
                val report = requireNotNull(AaInputs.button(code, down)).setTimestamp(1L).build()
                assertFalse(report.hasRelativeEvent())
                val key = report.keyEvent.keysList.single()
                assertEquals(code, key.keycode)
                assertEquals(down, key.down)
            }
            assertTrue(code in AaInputs.source(AaControls.ROTARY, geometry).keycodesSupportedList)
        }
    }

    @Test
    fun backSelectAndNudgesStayIndependentOfScroll() {
        for (code in listOf(4, 19, 20, 21, 22, 23)) {
            for (down in listOf(true, false)) {
                val event = requireNotNull(wire(code, down))
                assertFalse(event.hasRelativeEvent())
                val key = event.keyEvent.keysList.single()
                assertEquals(code, key.keycode)
                assertEquals(down, key.down)
            }
        }
        assertNull(AaInputs.button(65536, true))
        assertNull(AaInputs.button(65541, true))
    }

    @Test
    fun hierarchyKeysAreExplicitlyMappedAndNegotiatedWithoutChangingNormalRotary() {
        val app = RuntimeEnvironment.getApplication()
        val address = "AA:BB:CC:42:00:06"
        Schemes.identified(app, DeviceIdentity("AutoKit_test", "AutoKit", null, null, address = address))
        Schemes.use(app, address, null, Scheme.MERCEDES.id)
        val baseline = AaInputs.source(AaControls.ROTARY, geometry)
        assertTrue(AaInputs.hierarchyKeys(Schemes.aaScheme(app, address)).isEmpty())
        assertTrue(AaInputs.hierarchyKeys.none { it in baseline.keycodesSupportedList })
        val custom = Schemes.add(app, address, Scheme.MERCEDES)
            .with(Input.BACK, Gesture.HOLD, Action.NAVIGATE_OUT)
        Schemes.save(app, custom)
        Schemes.use(app, address, null, custom.id)
        val saved = Schemes.aaScheme(app, address)
        assertEquals(Action.NAVIGATE_OUT, saved.action(Input.BACK, Gesture.HOLD))
        val opted = AaInputs.hierarchyKeys(saved)
        assertEquals(setOf(263), opted)
        assertEquals(
            baseline.keycodesSupportedList.toSet() + 263,
            AaInputs.source(AaControls.ROTARY, geometry, opted).keycodesSupportedList.toSet(),
        )
        val completed = saved as Scheme.Custom
        Schemes.save(app, completed.with(Input.SELECT, Gesture.TWICE, Action.NAVIGATE_IN))
        val restored = Schemes.aaScheme(app, address)
        assertEquals(Action.NAVIGATE_IN, restored.action(Input.SELECT, Gesture.TWICE))
        assertEquals(setOf(262, 263), AaInputs.hierarchyKeys(restored))
        // The old negotiated session still permits only 263, even after the mapping edits.
        assertNull(AaInputs.report(AaControls.ROTARY, Action.NAVIGATE_IN, true, opted))
        assertNull(AaInputs.report(AaControls.ROTARY, Action.NAVIGATE_IN, false, opted))
        assertTrue(AaInputs.ROTARY in AaInputs.source(AaControls.ROTARY, geometry, opted).keycodesSupportedList)
        // Switching back to an existing scheme restores the original service declaration.
        Schemes.use(app, address, null, Scheme.MERCEDES.id)
        assertEquals(baseline, AaInputs.source(AaControls.ROTARY, geometry, AaInputs.hierarchyKeys(Schemes.aaScheme(app, address))))
    }

    @Test
    fun hierarchyReportsUseBalancedNativeKeyEdgesAndNeverEmitRelativeSteps() {
        val hierarchy = setOf(262, 263)
        val reports = mutableListOf<Wire.InputReport>()
        val edges = ActionEdges(key = { AaInputs.keyCode(AaControls.ROTARY, it) ?: it }) { action, down ->
            val report = requireNotNull(AaInputs.report(AaControls.ROTARY, action, down, hierarchy))
                .setTimestamp(1L).build()
            reports += AapMessage(Channel.INPUT, Wire.MsgType.EVENT_VALUE, report).parse(Wire.InputReport.newBuilder()).build()
        }
        assertNull(AaInputs.button(262, true))
        assertNull(AaInputs.report(AaControls.ROTARY, Action.NAVIGATE_OUT, true))
        edges.press("first", Action.NAVIGATE_OUT, true)
        edges.press("second", Action.NAVIGATE_OUT, true)
        edges.press("first", Action.NAVIGATE_OUT, false)
        edges.press("second", Action.NAVIGATE_OUT, false)
        edges.press("click", Action.NAVIGATE_IN, true)
        edges.press("click", Action.NAVIGATE_IN, false)
        assertTrue(reports.none { it.hasRelativeEvent() })
        assertEquals(
            listOf(263 to true, 263 to true, 263 to false, 262 to true, 262 to false),
            reports.map { it.keyEvent.keysList.single().let { key -> key.keycode to key.down } },
        )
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

    private fun micRequest(open: Boolean, window: Int = 8) = AapMessage(
        Channel.MIC, Media.MsgType.MEDIA_MESSAGE_MICROPHONE_REQUEST_VALUE,
        Media.MicrophoneRequest.newBuilder().setOpen(open).setMaxUnacked(window).build(),
    )

    @Test
    fun micOnlyAcknowledgesOpenOnPcmAndSendsNoSinkStartOrStop() {
        val wire = mutableListOf<AapMessage>()
        val closed = mutableListOf<Int>()
        lateinit var reader: Runnable
        var reads = 0
        val mic = AaMicrophone(
            Handler(Looper.getMainLooper()), { 42L },
            readPcm = { _, _, samples ->
                if (++reads == 1) {
                    samples[0] = 0x1234
                    320
                } else -1
            },
            closeInput = { _, id -> closed.add(id) },
            startReader = { reader = it },
            send = { wire.add(it) },
        )
        mic.voiceKey()
        mic.handle(micRequest(true))
        assertTrue(wire.isEmpty())
        reader.run()
        val response = Media.MsgType.MEDIA_MESSAGE_MICROPHONE_RESPONSE_VALUE
        assertEquals(listOf(response, Media.MsgType.MEDIA_MESSAGE_DATA_VALUE, response), wire.map { it.type })
        val started = wire.first().parse(Media.MicrophoneResponse.newBuilder()).build()
        assertEquals(0, started.status)
        assertEquals(listOf(started.sessionId), closed)
        assertEquals(654, wire[1].size)
        assertEquals(0x34, wire[1].data[14].toInt())
        assertEquals(0x12, wire[1].data[15].toInt())
        assertEquals(-7, wire.last().parse(Media.MicrophoneResponse.newBuilder()).build().status)
    }

    @Test
    fun closingWhileSetupIsPendingRetiresTheReaderAndTheGrant() {
        val wire = mutableListOf<AapMessage>()
        var opens = 0
        var closes = 0
        lateinit var reader: Runnable
        val mic = AaMicrophone(
            Handler(Looper.getMainLooper()), { opens++; 42L },
            readPcm = { _, _, _ -> error("stale reader") },
            closeInput = { _, _ -> closes++ },
            startReader = { reader = it },
            send = { wire.add(it) },
        )
        mic.voiceKey()
        mic.handle(micRequest(true))
        mic.handle(micRequest(false))
        reader.run()
        mic.handle(micRequest(true))
        mic.voiceKey()
        mic.handle(micRequest(true, 4097))
        assertEquals(1, opens)
        assertEquals(1, closes)
        assertEquals(listOf(-7, 0, -7, -7), wire.map { it.parse(Media.MicrophoneResponse.newBuilder()).build().status })
        mic.detach()
        mic.voiceKey()
        mic.handle(micRequest(true))
        assertEquals(1, opens)
    }

    @Test
    fun settingsChangeRevokesPendingAndInFlightGrants() {
        var opens = 0
        var closes = 0
        val mic = AaMicrophone(
            Handler(Looper.getMainLooper()), { opens++; 42L },
            closeInput = { _, _ -> closes++ },
            startReader = { error("stale request") },
            send = { true },
        )
        mic.voiceKey()
        mic.settingsChanged()
        mic.handle(micRequest(true))
        assertEquals(0, opens)
        lateinit var racing: AaMicrophone
        racing = AaMicrophone(
            Handler(Looper.getMainLooper()), { racing.settingsChanged(); 42L },
            closeInput = { _, _ -> closes++ },
            startReader = { error("stale request") },
            send = { true },
        )
        racing.voiceKey()
        racing.handle(micRequest(true))
        assertEquals(1, closes)
    }

    @Test
    fun aLargeAckWindowRejectsStaleOrOversizedCredits() {
        val window = MicWindow(8, 64)
        repeat(64) { assertTrue(window.reserve()) }
        window.ack(7, 64)
        window.ack(8, 65)
        window.ack(8, -1)
        assertFalse(window.reserve())
        window.ack(8, 64)
        assertTrue(window.reserve())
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
    fun mercedesMappingIsOptInAndNegotiationFollowsMappingOnlyInAutoMode() {
        val app = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:42:00:01"
        Schemes.identified(app, DeviceIdentity("AutoKit_test", "AutoKit", null, null, address = address))
        assertTrue(Schemes.controls(app, address).schemes.any { it.id == Scheme.MERCEDES.id })
        assertEquals(Scheme.DPAD, Schemes.aaScheme(app, address))
        assertEquals(AaVehicleType.MOTORCYCLE, DevicePrefs.resolvedAaVehicleType(app, address))
        assertEquals(AaControls.HYBRID, DevicePrefs.resolvedAaControls(app, address, true))
        Schemes.use(app, address, null, Scheme.MERCEDES.id)
        val controls = DevicePrefs.resolvedAaControls(app, address, true)
        assertEquals(AaControls.ROTARY, controls)
        assertEquals(AaVehicleType.CAR, DevicePrefs.resolvedAaVehicleType(app, address))
        assertEquals(1, AaVehicleType.CAR.wireValue)
        assertEquals(3, AaVehicleType.MOTORCYCLE.wireValue)
        val source = AaInputs.source(controls, AaGeometry(geometry.picture, geometry.density, 237 to 355))
        assertTrue(AaInputs.ROTARY in source.keycodesSupportedList)
        assertFalse(source.hasTouchpad())
        assertFalse(source.hasTouchscreen())
        assertTrue((19..23).all { it in source.keycodesSupportedList })
        assertEquals(AaControls.TOUCH, DevicePrefs.resolvedAaControls(app, address, false))
        assertEquals(Action.DOWN, Schemes.aaScheme(app, address).action(Input.SWIPE_DOWN))
        assertEquals(Action.LEFT, Schemes.aaScheme(app, address).action(Input.LEFT))
        DevicePrefs.setAaControls(app, address, AaControls.HYBRID)
        assertEquals(AaControls.HYBRID, DevicePrefs.resolvedAaControls(app, address, true))
        assertEquals(AaVehicleType.CAR, DevicePrefs.resolvedAaVehicleType(app, address))
        DevicePrefs.setAaControls(app, address, AaControls.AUTO)
        val custom = Schemes.add(app, address, Scheme.MERCEDES)
        val saved = Schemes.custom(app).single { it.id == custom.id }
        assertEquals(AaControls.ROTARY, saved.preferredAaControls)
        assertEquals(AaVehicleType.CAR, saved.aaVehicleType)
        Schemes.use(app, address, null, custom.id)
        assertEquals(AaControls.ROTARY, DevicePrefs.resolvedAaControls(app, address, true))
        assertEquals(AaVehicleType.CAR, DevicePrefs.resolvedAaVehicleType(app, address))
        Schemes.delete(app, saved)
        // Upstream restores the scheme that the deleted copy was based on.
        assertEquals(AaControls.ROTARY, DevicePrefs.resolvedAaControls(app, address, true))
        Schemes.use(app, address, null, Scheme.DPAD.id)
        assertEquals(AaControls.HYBRID, DevicePrefs.resolvedAaControls(app, address, true))
        assertEquals(AaVehicleType.MOTORCYCLE, DevicePrefs.resolvedAaVehicleType(app, address))
    }

    @Test
    fun importsExistingForkPresetBeforeFirstReconnect() {
        val app = RuntimeEnvironment.getApplication()
        val address = "AA:BB:CC:42:00:03"
        Profiles.global(app).edit()
            .putString("switchgear_choices", """{"$address":"mercedes-comand-autokit"}""")
            .remove("switchgear_modes_carried").remove("switchgear_fork_choices_carried").apply()
        assertEquals(Scheme.MERCEDES.id, Schemes.aaScheme(app, address).id)
        Schemes.identified(app, DeviceIdentity("AutoKit_test", "AutoKit", null, null, address = address))
        Schemes.declared(app, address, intArrayOf(19, 20, 21, 22, 23, 65536, 65537, 65538, 65539, 65540, 65541))
        assertEquals(Scheme.MERCEDES.id, Schemes.aaScheme(app, address).id)
        assertEquals(AaVehicleType.CAR, DevicePrefs.resolvedAaVehicleType(app, address))
        assertEquals(AaControls.ROTARY, DevicePrefs.resolvedAaControls(app, address, true))
    }

    @Test
    fun migratedDirectChoiceStaysOnAControllerWithDifferentDefaults() {
        val app = RuntimeEnvironment.getApplication()
        val address = "AA:BB:CC:42:00:04"
        Profiles.global(app).edit()
            .putString("switchgear_choices", """{"$address":"direct"}""")
            .remove("switchgear_modes_carried").remove("switchgear_fork_choices_carried").apply()
        Schemes.identified(app, DeviceIdentity(null, "Bike", "FA85", "CFMoto", address = address))
        assertEquals(Scheme.DPAD.id, Schemes.aaScheme(app, address).id)
    }

    @Test
    fun customAaPresetSurvivesNewHidDeclaration() {
        val app = RuntimeEnvironment.getApplication()
        val address = "AA:BB:CC:42:00:05"
        Schemes.identified(app, DeviceIdentity("AutoKit_test", "AutoKit", null, null, address = address))
        Schemes.use(app, address, null, Scheme.MERCEDES.id)
        Schemes.setAaPreset(app, address, AaControls.ROTARY, AaVehicleType.CAR)
        val saved = Schemes.aaScheme(app, address)
        Schemes.declared(app, address, intArrayOf(19, 20, 23))
        val restored = Schemes.aaScheme(app, address)
        assertEquals(saved.id, restored.id)
        assertEquals(AaControls.ROTARY, restored.preferredAaControls)
        assertEquals(AaVehicleType.CAR, restored.aaVehicleType)
        assertEquals(Action.DOWN, restored.action(Input.SWIPE_DOWN))
    }

    @Test
    fun overridesArePerDeviceAndSwipeRemappingDoesNotChangeTiltOrBack() {
        val app = RuntimeEnvironment.getApplication()
        val address = "aa:bb:cc:10:00:01"
        DevicePrefs.setAaControls(app, address, AaControls.ROTARY)
        assertEquals(AaControls.ROTARY, DevicePrefs.aaControls(app, address.uppercase()))
        assertEquals(AaControls.AUTO, DevicePrefs.aaControls(app, "aa:bb:cc:10:00:02"))
        assertEquals(AaControls.AUTO, AaControls.fromPreference("unknown"))
        val custom = Schemes.add(app, address, Scheme.DPAD)
        Schemes.save(app, custom.copy(actions = custom.actions + (Input.SWIPE_LEFT to Action.BACK)))
        val saved = Schemes.custom(app).single { it.id == custom.id }
        assertEquals(Action.BACK, saved.action(Input.SWIPE_LEFT))
        assertEquals(Action.LEFT, saved.action(Input.LEFT))
        assertEquals(Action.BACK, saved.action(Input.BACK))
        assertEquals(Action.NEXT, saved.action(Input.DIAL_RIGHT))
        Schemes.delete(app, saved)
    }
}
