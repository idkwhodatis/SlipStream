package io.github.cfraz89.slipstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoKitIdentityTest {
    @Test
    fun bluetoothPrefixStillWorksBeforeIdentification() {
        assertTrue(AutoKitIdentity.matches("AUTOKIT_558"))
        assertFalse(AutoKitIdentity.matches("My car"))
    }

    @Test
    fun renamedDongleUsesCapturedAccessoryIdentityAfterIdentification() {
        val renamed = DeviceIdentity("My car", "My car", "Magic-Car-Link-1.00", "Magic Tec.")
        assertTrue(AutoKitIdentity.matches("My car", renamed))
        assertTrue(Reconnects.recoverScreen(AutoKitIdentity.matches("My car", renamed), true, "Screen transmit stalled"))
        assertTrue(AutoKitIdentity.matches(null, renamed.copy(bluetoothName = null)))
    }

    @Test
    fun otherDevicesAndIncompleteSignaturesDoNotInheritAdapterQuirks() {
        val unknownMaker = DeviceIdentity("Car", "Car", "Magic-Car-Link-1.00", null)
        val otherModel = DeviceIdentity("Car", "Car", "Different", "Magic Tec.")
        assertFalse(AutoKitIdentity.matches("Car", unknownMaker))
        assertFalse(AutoKitIdentity.matches("Car", unknownMaker.copy(manufacturer = "Other")))
        assertFalse(AutoKitIdentity.matches("Car", otherModel))
        assertFalse(AutoKitIdentity.matches(null))
    }

    @Test
    fun accessoryNamePrefixStillWorksWhenBluetoothNameDiffers() {
        assertTrue(AutoKitIdentity.matches("My car", DeviceIdentity("My car", "AutoKit_558", null, null)))
        assertTrue(AutoKitIdentity.matches("My car", DeviceIdentity("My car", "Alias", "AutoKit", null)))
    }
}
