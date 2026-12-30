package win.tshm.signalims.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import win.tshm.signalims.R
import win.tshm.signalims.control.LineState

class RestoreHintTest {
    @Test fun onlyRequestFirstApplicationForConfirmedUnconfiguredLines() {
        val base = LineState(0, true, true, false)
        assertEquals(R.string.restore_available_after_settings_are_applied_to, restoreHint(base))
        assertNull(restoreHint(base.copy(profileCode = 1)))
        for (code in listOf(0, 1)) {
            val current = base.copy(profileCode = code)
            for (state in listOf(current.copy(volte = null), current.copy(vowifi = null),
                current.copy(profileMissing = true), current.copy(conflict = true),
                current.copy(profileError = "error"), current.copy(blocked = "reason"),
                current.copy(pending = true), current.copy(profilePending = true))) {
                assertEquals(R.string.restore_check_sim_status, restoreHint(state))
            }
        }
    }
}
