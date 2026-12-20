package win.tshm.signalims.ui

import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class NetworkFindingsTest {
    private val first = Identity(7, 0, -1, false)
    private val second = Identity(8, 1, 123, true)
    private val now = LocalDateTime.parse("2026-01-02T00:01")
    private val rejection = "wifi 0 7 2026-01-01T23:59:58.123456 DISCONNECTED IWLAN_USER_UNKNOWN"
    private val both = "slot 0\nlte 3\nslot 1\nlte 2\n$rejection"
    private val failed = Diagnosis(3, true, true, Snapshot.parse("SIGNAL2 110000"), false, false,
        network = networkFindings(first, both, now))

    @Test fun simBrandDoesNotRequireKnownCarrierId() {
        val operator = requireNotNull(identifyOperator("Yandex VoWiFi", "250", "ru"))
        assertEquals("Яндекс", operator.russian)
        assertNotNull(operator.logo)
        assertEquals(operator, identifyOperator("Яндекс Мобайл", "250", null))
        assertNull(identifyOperator("Yandex travel", "250", "ru"))
        assertNull(identifyOperator("Yandex", "310", "us"))
    }

    @Test fun twoLinesHaveIndependentResults() {
        assertEquals(NetworkFindings(true, true), failed.network)
        assertFalse(networkFindings(second, both, now).any)
        assertFalse(networkFindings(first.copy(subId = 9), both, now).wifiUnknown)
        assertFalse(networkFindings(first.copy(slot = 1), both, now).wifiUnknown)
    }

    @Test fun freshFailureCanCrossMidnightButNotSurviveAReconnect() {
        for (next in listOf("CONNECTED NONE", "CONNECTING NONE", "DISCONNECTED IWLAN_PLMN_NOT_ALLOWED")) {
            val rows = both + "\nwifi 0 7 2026-01-02T00:00:20 $next"
            assertFalse(networkFindings(first, rows, now).wifiUnknown)
        }
        assertFalse(networkFindings(first, both, now.plusMinutes(10)).wifiUnknown)
        assertFalse(networkFindings(first, both, now.minusMinutes(2)).wifiUnknown)
    }

    @Test fun malformedOrMissingDataIsNotARejection() {
        for (bad in listOf("", "denied", "slot 1\nlte 3", "slot 0\nlte 1", "slot 0\nlte 3\nslot 0",
            "wifi 0 7 unknown DISCONNECTED IWLAN_USER_UNKNOWN"))
            assertFalse(networkFindings(first, bad, now).any)
    }

    @Test fun explainOnlyEnabledServices() {
        assertEquals(NetworkFindings(true), failed.network.forCalls(1))
        assertEquals(NetworkFindings(false, true), failed.network.forCalls(2))
        assertFalse(failed.network.forCalls(0).any)
        assertTrue(failed.advice()!!.contains("VOPS_NOT_SUPPORTED"))
        assertTrue(failed.advice()!!.contains("IWLAN_USER_UNKNOWN"))
        val unspecified = failed.copy(network = NetworkFindings()).advice()!!
        assertFalse(unspecified.contains("IWLAN"))
        assertTrue(unspecified.contains("Android"))
        assertFalse(failed.copy(allowed = 0).advice()!!.contains("IWLAN"))
        assertFalse(failed.copy(issue = DiagnosticIssue.OFFLINE).advice()!!.contains("IWLAN"))
    }

    @Test fun successSupersedesBothReasons() {
        val current = failed.withVoice(first, LineState(0, true, true, true, wifiVoice = true, voiceOrder = 20))
        assertNull(current.advice())
        assertFalse(current.network.any)
        assertFalse(current.withVoice(first, LineState(0, true, true, false, voiceOrder = 21)).network.any)
    }
}
