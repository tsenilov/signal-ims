package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class SupportCopyTest {
    @Test fun expiredFailureNeverReplacesClipboard() {
        val failure = ImsFailure(100_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED)
        val boundary = failure.at + 86_400_000L
        val report = Diagnosis(3, true, true, Snapshot(true, true, true, wifiVoice = true),
            true, false, at = boundary - 1000, network = NetworkFindings(failures = listOf(failure)))
        var clipboard = "existing"
        assertFalse(report.copySupport(boundary + 1) { clipboard = it })
        assertEquals("existing", clipboard)
        assertFalse(report.copy(settingsAt = failure.at).copySupport(boundary - 1) { clipboard = it })
        assertEquals("existing", clipboard)
        assertTrue(report.copySupport(boundary - 1) { clipboard = it })
        assertTrue("ERROR_UNSPECIFIED" in clipboard)
    }
}
