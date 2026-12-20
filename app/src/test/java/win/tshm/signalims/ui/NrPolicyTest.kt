package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.profileKeys

class NrPolicyTest {
    @Test fun missingOrUnfamiliarPolicyIsNeverPresentedAsDisabled() {
        assertEquals(NrPolicy.Unknown, nrPolicy(null))
        assertEquals(NrPolicy.Unknown, nrPolicy(intArrayOf(1, 3)))
        assertEquals(NrPolicy.Disabled, nrPolicy(intArrayOf()))
    }

    @Test fun modesAreIndependentAndOrderDoesNotMatter() {
        assertEquals(NrPolicy.Nsa, nrPolicy(intArrayOf(1)))
        assertEquals(NrPolicy.Sa, nrPolicy(intArrayOf(2)))
        assertEquals(NrPolicy.Both, nrPolicy(intArrayOf(1, 2)))
        assertEquals(NrPolicy.Both, nrPolicy(intArrayOf(2, 1, 2)))
    }

    @Test fun displayDoesNotAffectRecoveryOrProfileWrites() {
        assertFalse("carrier_nr_availabilities_int_array" in profileKeys)
    }
}
