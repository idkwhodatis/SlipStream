package io.github.cfraz89.slipstream.aa

import android.view.KeyEvent
import io.github.cfraz89.slipstream.Action
import io.github.cfraz89.slipstream.ActionGroup
import io.github.cfraz89.slipstream.Scheme
import io.github.cfraz89.slipstream.aa.proto.Control
import io.github.cfraz89.slipstream.aa.proto.Input

/** AAP negotiates input capabilities on connection. Android Auto chooses the actual taskbar. */
enum class AaControls(val label: String, val detail: String, val rotary: Boolean, val touch: Boolean) {
    AUTO("Auto", "Use the selected switchgear preset if supported, otherwise detect rotary and touch", false, true),
    HYBRID("Rotary + touch", "Keep touch and use the dial for focus. If focus stays inside a split-screen card, try Rotary only.", true, true),
    ROTARY("Rotary only", "Prefer the controller layout. Touchscreen and phone touch input are disabled.", true, false),
    PAD("Rotary + pad (test)", "Rotary only plus the real navigation-pad declaration. Try for split-card focus; gestures follow the selected mapping.", true, false),
    TOUCH("Touch + arrows", "Use the original layout with arrow keys for dial steps. The taskbar may stay on the side.", false, true);

    fun resolve(detected: Boolean) = if (this == AUTO) {
        if (detected) HYBRID else TOUCH
    } else this

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/** Vehicle class in AAP HeadUnitInfo. */
enum class AaVehicleType(val wireValue: Int) {
    CAR(1),
    MOTORCYCLE(3),
}

internal object AaInputs {
    // AAP relative axis, never sent in a key_event.
    const val ROTARY = 0x10000
    val keys = listOf(3, 4, 19, 20, 21, 22, 23, 84, 85, 87, 88, 126, 127) +
        Action.entries.filter { it.group == ActionGroup.APP }.mapNotNull { it.key }

    // Optional native hierarchy navigation (Android KeyEvent 262/263). Advertise only the
    // mappings actually selected for this connection, rather than changing normal rotary SDP.
    val hierarchyKeys = setOf(KeyEvent.KEYCODE_NAVIGATE_IN, KeyEvent.KEYCODE_NAVIGATE_OUT)

    fun hierarchyKeys(mapping: Scheme): Set<Int> =
        (mapping.actions.values + mapping.doublePress.values + mapping.longPress.values)
            .mapNotNull { it.key }.filter { it in hierarchyKeys }.toSet()

    fun supports(code: Int, hierarchy: Set<Int>) = code in keys || (code in hierarchyKeys && code in hierarchy)

    fun source(mode: AaControls, geometry: AaGeometry, hierarchy: Set<Int> = emptySet()): Control.Service.InputSourceService {
        val service = Control.Service.InputSourceService.newBuilder().addAllKeycodesSupported(keys)
            .addAllKeycodesSupported(hierarchyKeys.filter { it in hierarchy })
        if (mode.rotary) service.addKeycodesSupported(ROTARY)
        if (mode.touch) {
            service.setTouchscreen(
                Control.Service.InputSourceService.TouchConfig.newBuilder()
                    .setWidth(geometry.frameWidth).setHeight(geometry.frameHeight),
            )
        }
        if (mode == AaControls.PAD) {
            geometry.navigationPad?.let { (width, height) ->
                service.setTouchpad(
                    Control.Service.InputSourceService.TouchPadConfig.newBuilder()
                        .setWidth(width).setHeight(height).setUiNavigation(true)
                        .setUiAbsolute(false).setTapAsSelect(false),
                )
            }
        }
        return service.build()
    }

    fun button(code: Int, down: Boolean, hierarchy: Set<Int> = emptySet()): Input.InputReport.Builder? {
        if (!supports(code, hierarchy)) return null
        val event = Input.KeyEvent.newBuilder()
            .addKeys(Input.Key.newBuilder().setKeycode(code).setDown(down).setMetastate(0).setLongpress(false))
        return Input.InputReport.newBuilder().setKeyEvent(event)
    }

    /** A wheel detent is a single delta. Tilts and Back have distinct press and release edges. */
    fun report(mode: AaControls, action: Action, down: Boolean, hierarchy: Set<Int> = emptySet()): Input.InputReport.Builder? {
        if (mode.rotary && (action == Action.NEXT || action == Action.PREVIOUS)) {
            if (!down) return null
            val delta = if (action == Action.NEXT) 1 else -1
            val event = Input.RelativeEvent.newBuilder()
                .addData(Input.RelativeEvent_Rel.newBuilder().setKeycode(ROTARY).setDelta(delta))
            return Input.InputReport.newBuilder().setRelativeEvent(event)
        }
        return button(keyCode(mode, action) ?: return null, down, hierarchy)
    }

    /** Wire aliases share a held key, but a native relative detent is not a button. */
    fun keyCode(mode: AaControls, action: Action): Int? {
        if (mode.rotary && (action == Action.NEXT || action == Action.PREVIOUS)) return null
        return when (action) {
            Action.NEXT, Action.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            Action.PREVIOUS, Action.UP -> KeyEvent.KEYCODE_DPAD_UP
            Action.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            Action.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            Action.SELECT -> KeyEvent.KEYCODE_DPAD_CENTER
            Action.BACK -> KeyEvent.KEYCODE_BACK
            Action.DASH -> KeyEvent.KEYCODE_HOME
            Action.VOICE -> KeyEvent.KEYCODE_SEARCH
            else -> action.key
        }
    }
}
