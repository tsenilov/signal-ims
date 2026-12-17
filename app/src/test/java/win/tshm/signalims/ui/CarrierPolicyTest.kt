package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test

class CarrierPolicyTest {
    @Test fun unknownCarrierDoesNotShowPlatformDefaults() {
        val flags = profileFlags(false) { error("Unidentified profile must not be used") }
        assertEquals(4, flags.size)
        assertTrue(flags.values.all { it == Policy.UNKNOWN })
    }

    @Test fun missingFlagsAreDifferentFromExplicitFalse() {
        val flags = profileFlags(true) { key ->
            when (key) {
                "carrier_volte_available_bool" -> true
                "carrier_wfc_ims_available_bool" -> false
                else -> null
            }
        }
        assertEquals(Policy.ALLOWED, flags[ProfileFlag.VOLTE])
        assertEquals(Policy.BLOCKED, flags[ProfileFlag.WIFI])
        assertEquals(Policy.UNKNOWN, flags[ProfileFlag.VONR])
        assertEquals(Policy.UNKNOWN, flags[ProfileFlag.UT])
    }
}
