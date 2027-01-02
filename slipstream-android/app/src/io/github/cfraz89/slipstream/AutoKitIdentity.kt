package io.github.cfraz89.slipstream

/** AutoKit's Bluetooth and accessory names can be changed in the adapter's settings. */
internal object AutoKitIdentity {
    fun matches(bluetoothName: String?, identity: DeviceIdentity? = null): Boolean =
        listOf(bluetoothName, identity?.bluetoothName, identity?.name, identity?.model)
            .any { it?.startsWith("AutoKit", ignoreCase = true) == true } ||
            (identity?.model.equals("Magic-Car-Link-1.00", ignoreCase = true) &&
                identity?.manufacturer.equals("Magic Tec.", ignoreCase = true))
}
