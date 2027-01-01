package io.github.cfraz89.slipstream

import android.content.Context
import io.github.cfraz89.slipstream.aa.AaControls
import io.github.cfraz89.slipstream.aa.AaResolution
import io.github.cfraz89.slipstream.aa.AaVehicleType
import org.json.JSONObject

enum class VehicleMicMode(val label: String, val detail: String) {
    AUTO("Auto", "Prefer the vehicle speech channel, then a compatible vehicle input"),
    SPEECH("Speech only", "Only use the vehicle speech recognition channel"),
    OFF("Disabled", "Never request microphone audio");

    companion object {
        fun from(value: String) = entries.firstOrNull { it.name == value } ?: AUTO
    }
}

enum class PadSensitivity(val label: String, val threshold: Int) {
    LOW("Low", 40), NORMAL("Normal", 24), HIGH("High", 12)
}

/** Settings of a device's screen, by its address. */
object DevicePrefs {
    private const val KEY = "unit_settings"
    private const val KEY_CARRIED = "unit_settings_carried"

    /** Copied from each profile's prefs to its devices on first read, then removed there. */
    private val CARRIED = listOf(
        ScreenStream.KEY_SCALE, ScreenStream.KEY_DENSITY, VideoInsets.KEY, VideoInsets.KEY_CUSTOM,
    )

    /** The device connected, else the last to link. */
    fun current(context: Context): String? = Profiles.activeDeviceAddress() ?: Bluetooth.lastDevice(context)

    /** [address]'s value, else [Profiles.setting]'s. */
    fun get(context: Context, address: String?, key: String, fallback: String): String {
        val stored = address?.let { read(context).optJSONObject(it.uppercase())?.optString(key)?.ifEmpty { null } }
        return stored ?: Profiles.setting(context, key, fallback)
    }

    private const val MIC = "vehicle_mic"

    fun vehicleMic(context: Context, address: String) =
        VehicleMicMode.from(get(context, address, MIC, ""))

    fun setVehicleMic(context: Context, address: String, value: VehicleMicMode) =
        put(context, address, MIC, value.name)

    private const val AA_RESOLUTION = "aa_resolution"
    private const val PAD = "pad_sensitivity"

    fun sensitivity(context: Context, address: String): PadSensitivity {
        val saved = get(context, address, PAD, "")
        return PadSensitivity.entries.firstOrNull { it.name == saved } ?: PadSensitivity.NORMAL
    }

    fun setSensitivity(context: Context, address: String, value: PadSensitivity) =
        put(context, address, PAD, value.name)

    private const val AA_CONTROLS = "aa_controls"

    fun aaControls(context: Context, address: String? = current(context)): AaControls =
        AaControls.fromPreference(get(context, address, AA_CONTROLS, ""))

    fun resolvedAaControls(context: Context, address: String?, detectedRotary: Boolean): AaControls {
        val chosen = aaControls(context, address)
        if (chosen != AaControls.AUTO) return chosen.resolve(detectedRotary)
        val preferred = address?.let { Schemes.aaScheme(context, it).preferredAaControls }
        if (preferred != null && (!preferred.rotary || detectedRotary)) return preferred.resolve(detectedRotary)
        return AaControls.AUTO.resolve(detectedRotary)
    }

    fun resolvedAaVehicleType(context: Context, address: String?): AaVehicleType =
        address?.let { Schemes.aaScheme(context, it).aaVehicleType } ?: AaVehicleType.MOTORCYCLE

    fun setAaControls(context: Context, address: String, controls: AaControls) =
        put(context, address, AA_CONTROLS, controls.name)

    fun aaResolution(context: Context, address: String? = current(context)): AaResolution =
        AaResolution.fromPreference(get(context, address, AA_RESOLUTION, ""))

    fun setAaResolution(context: Context, address: String, resolution: AaResolution) =
        put(context, address, AA_RESOLUTION, resolution.name)

    /** Null removes it. */
    @Synchronized
    fun put(context: Context, address: String, key: String, value: String?) {
        val all = read(context)
        val device = all.optJSONObject(address.uppercase()) ?: JSONObject()
        if (value == null) device.remove(key) else device.put(key, value)
        all.put(address.uppercase(), device)
        Profiles.global(context).edit().putString(KEY, all.toString()).apply()
    }

    @Synchronized
    fun forget(context: Context, address: String) {
        val all = read(context).apply { remove(address.uppercase()) }
        Profiles.global(context).edit().putString(KEY, all.toString()).apply()
    }

    @Synchronized
    private fun read(context: Context): JSONObject {
        val global = Profiles.global(context)
        val all = global.getString(KEY, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        if (global.getBoolean(KEY_CARRIED, false)) return all
        val assigned = Profiles.devices(context).map { it.address.uppercase() }.toSet()
        val unassigned = Devices.all(context).map { it.address.uppercase() }.filter { it !in assigned }
        val default = Profiles.default(context).id
        for (profile in Profiles.all(context)) {
            val prefs = Profiles.prefsOf(context, profile.id)
            val values = CARRIED.mapNotNull { key -> prefs.getString(key, null)?.let { key to it } }
            val addresses = Profiles.devicesOf(context, profile.id).map { it.address.uppercase() } +
                if (profile.id == default) unassigned else emptyList()
            for (address in addresses) {
                val device = all.optJSONObject(address) ?: JSONObject()
                for ((key, value) in values) if (!device.has(key)) device.put(key, value)
                all.put(address, device)
            }
            prefs.edit().apply { CARRIED.forEach(::remove) }.apply()
        }
        global.edit().putString(KEY, all.toString()).putBoolean(KEY_CARRIED, true).apply()
        return all
    }
}
