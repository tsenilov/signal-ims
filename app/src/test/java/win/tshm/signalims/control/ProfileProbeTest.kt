package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class ProfileProbeTest {
    private val id = Identity(11, 1, 21, true)
    private val bridge = ProbeBridge()
    private fun response(payload: String) = "INSTRUMENTATION_RESULT: signal=$payload\nINSTRUMENTATION_CODE: -1"

    @Test fun matchingReadReachesOnlySelectedSim() {
        val report = bridge.run(id) { key ->
            assertNull(bridge.receive("wrong"))
            assertNull(ProfileQueue().take(key))
            assertEquals(id,bridge.receive(key))
            assertNull(bridge.receive(key))
            response("PROBE_3_3_OCCUPIED")
        }
        assertTrue(report.contains("Право на запись не проверялось"))
        assertTrue(report.contains("В профиле есть изменения"))
    }
    @Test fun anotherProcessOrFabricatedResultCannotConfirmTheExchange() {
        val report = bridge.run(id) { key ->
            assertNull(ProbeBridge().receive(key))
            response("PROBE_3_3_CLEAN")
        }
        assertTrue(report.contains("Нет связи"))
        assertFalse(report.contains("Метод доступен"))
    }
    @Test fun failedLaunchDiscardsReadAndNextSimCanCheck() {
        var old = ""
        assertThrows(IllegalStateException::class.java) {
            bridge.run(id) { old = it; error("lost") }
        }
        val other = id.copy(subId = 12, slot = 0)
        val report = bridge.run(other) { key ->
            assertNull(bridge.receive(old))
            assertEquals(other,bridge.receive(key))
            response("PROBE_0_3_OCCUPIED")
        }
        assertTrue(report.contains("недоступен"))
    }
    @Test fun abortedOrTruncatedReadNeverReportsAvailability() {
        val normal = response("PROBE_3_3_CLEAN")
        for (invalid in listOf(normal + "\nINSTRUMENTATION_ABORTED: process died",
            normal.replace("-1","0"), normal + "\n" + normal, normal.substringBefore("\n"),
            normal + "\nINSTRUMENTATION_RESULT: shortMsg=failed")) {
            assertFalse(probeReport(invalid,true).contains("Метод доступен"))
        }
        for (failure in listOf("PROBE_AMBIGUOUS", "PROBE_LAYERS", "PROBE_WAIT", "PROBE_PROCESS")) {
            assertFalse(probeReport(response(failure),true).contains("Метод доступен"))
        }
    }
}

internal class VoiceReadbackTest {
    @Test fun delayedWifiActivationRefreshesBothAndroidSwitchAndVoice() {
        val lte = LineState(1,true,false,true,lteVoice = true,wifiVoice = false)
        val wifi = lte.withReadback(Snapshot.parse("SIGNAL1 11101"),null,true,3)
        assertEquals(true,wifi.vowifi)
        assertEquals(true,wifi.wifiVoice)
        assertEquals(false,wifi.lteVoice)
        assertEquals(3,wifi.availableVoice)
        assertNull(wifi.blocked)
    }

    @Test fun changesDuringRegistrationRetainRollbackButBlockConflictingAction() {
        val old = Settings(true,false)
        val journal = Record(old,Settings(true,true))
        val line = LineState(1,true,true,true)
        val changed = line.withReadback(Snapshot.parse("SIGNAL1 01000"),journal,true,1)
        assertEquals(old,changed.restore)
        assertTrue(changed.conflict)
        val back = changed.withReadback(Snapshot.parse("SIGNAL1 10110"),journal,false,3)
        assertTrue(back.pending)
        assertFalse(back.conflict)
        assertNotNull(back.blocked)
    }
}
