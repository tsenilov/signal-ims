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
        assertTrue(failed.network.noLteVoice && failed.network.wifiUnknown)
        assertTrue(requireNotNull(failed.network.wifiAt) < requireNotNull(failed.network.lteAt))
        assertFalse(networkFindings(second, both, now).any)
        assertFalse(networkFindings(first.copy(subId = 9), both, now).wifiUnknown)
        assertFalse(networkFindings(first.copy(slot = 1), both, now).wifiUnknown)
    }

    @Test fun freshFailureCanCrossMidnightButNotSurviveAReconnect() {
        for (next in listOf("CONNECTED NONE", "CONNECTING NONE", "DISCONNECTED IWLAN_PLMN_NOT_ALLOWED")) {
            val rows = both + "\nwifi 0 7 2026-01-02T00:00:20 $next"
            assertFalse(networkFindings(first, rows, now).wifiUnknown)
        }
        assertTrue(networkFindings(first, both, now.plusMinutes(10)).wifiUnknown)
        assertFalse(networkFindings(first, both, now.plusDays(1)).wifiUnknown)
        assertFalse(networkFindings(first, both, now.minusMinutes(2)).wifiUnknown)
    }

    @Test fun malformedOrMissingDataIsNotARejection() {
        for (bad in listOf("", "denied", "slot 1\nlte 3", "slot 0\nlte 1", "slot 0\nlte 3\nslot 0",
            "wifi 0 7 unknown DISCONNECTED IWLAN_USER_UNKNOWN"))
            assertFalse(networkFindings(first, bad, now).any)
    }

    @Test fun explainOnlyEnabledServices() {
        assertEquals(NetworkFindings(true, lteAt = failed.network.lteAt), failed.network.forCalls(1))
        assertEquals(NetworkFindings(false, true, wifiAt = failed.network.wifiAt), failed.network.forCalls(2))
        assertFalse(failed.network.forCalls(0).any)
        assertFalse(failed.advice()!!.contains("VOPS_NOT_SUPPORTED"))
        assertFalse(failed.advice()!!.contains("IWLAN_USER_UNKNOWN"))
        assertFalse(failed.copy(network = NetworkFindings()).supportText().contains("IWLAN"))
        assertFalse(failed.copy(allowed = 0).advice()!!.contains("IWLAN"))
        assertFalse(failed.copy(issue = DiagnosticIssue.OFFLINE).advice()!!.contains("IWLAN"))
    }

    @Test fun compactCardDoesNotPresentHistoricRejectionsAsCurrent() {
        val mixed = failed.network.summary(oldLte = false, oldWifi = true)
        assertTrue("VoLTE недоступен" in mixed)
        assertTrue("VoWiFi · Нет свежих данных" in mixed)
        assertFalse("не распознала" in mixed)
        val old = failed.network.summary(oldLte = true, oldWifi = true)
        assertFalse("недоступен" in old)
        assertFalse("не распознала" in old)
        assertTrue("не распознала" in failed.network.summary(oldLte = false, oldWifi = false))
    }

    @Test fun newerReadingReplacesFailureEvidenceAndRespectsEnabledCalls() {
        val line = LineState(0, true, true, false, voiceOrder = 20)
        assertFalse(failed.withVoice(first, line).network.any)
        val lteOnly = failed.copy(vowifi = false).withVoice(first, line.copy(findings = failed.network))
        assertTrue(lteOnly.network.noLteVoice)
        assertFalse(lteOnly.network.wifiUnknown)
        assertFalse(lteOnly.supportText().contains("IWLAN"))
    }

    @Test fun successSupersedesBothReasons() {
        val current = failed.withVoice(first, LineState(0, true, true, true, wifiVoice = true, voiceOrder = 20))
        assertNull(current.advice())
        assertFalse(current.network.any)
        assertFalse(current.withVoice(first, LineState(0, true, true, false, voiceOrder = 21)).network.any)
    }

    @Test fun staleBoundaryAndClockChangeAreConservative() {
        assertFalse(isOldFinding(1000, 600999))
        assertTrue(isOldFinding(1000, 601000))
        assertTrue(isOldFinding(1000, 999))
    }

    @Test fun supportMessageOnlyUsesConfirmedPublicFacts() {
        val text = failed.supportText()
        assertTrue(text.contains("IWLAN_USER_UNKNOWN"))
        assertTrue(text.contains("VOPS_NOT_SUPPORTED"))
        assertFalse(text.contains("subId") || text.contains("Identity") || text.contains("wifi 0 7"))
        assertFalse(failed.copy(vowifi = false).supportText().contains("IWLAN"))
        assertEquals("", failed.copy(voice = null).supportText())
        assertEquals("", failed.copy(voice = Snapshot.parse("SIGNAL2 111010")).supportText())
        assertEquals("", failed.copy(issue = DiagnosticIssue.OFFLINE).supportText())
    }

    @Test fun evidenceIsNeverAnEditOrOfflineStatus() {
        val line = LineState(0, true, true, false, findings = failed.network)
        assertEquals(line.copy(findings = NetworkFindings()).editBasis(), line.editBasis())
        assertFalse(line.offline(null).findings.any)
        assertFalse(line.withReadback(Snapshot.parse("SIGNAL2 111010"), null, true, 3).findings.any)
    }

    @Test fun recentSessionIsReusableOnlyForTheRightSimAndOrder() {
        val row = LineState(0, true, true, false, checkedAt = 2000, voiceElapsed = 100L,
            voiceOrder = 8, findings = failed.network)
        val fresh = requireNotNull(row.recentDiagnosis(first, null, 15_100L, 3))
        assertEquals(failed.network, fresh.network)
        assertEquals(2000L, fresh.at)
        assertNull(row.recentDiagnosis(second, null, 200, 3))
        assertEquals(fresh, row.recentDiagnosis(first, null, 120_100L, 3))
        val historical = fresh.copy(previousOnly = true)
        assertEquals(historical, row.recentDiagnosis(first, null, 120_101L, 3))
        assertEquals(historical, row.recentDiagnosis(first, null, 600_099L, 3))
        assertNull(row.recentDiagnosis(first, null, 600_100L, 3))
        assertNull(row.recentDiagnosis(first, null, 99L, 3))
        assertNull(row.recentDiagnosis(first, LiveIms(first, true, Bearer.WIFI, true, 2500L, 9), 120, 3))
        assertNull(row.copy(blocked = NO_WIFI).recentDiagnosis(first, null, 130, 3))
    }

    @Test fun stoppingTheScreenInvalidatesTheSelectedSubscription() {
        ImsEvents.start()
        try {
            ImsEvents.select(first)
            assertTrue(ImsEvents.selected(first))
            ImsEvents.select(second)
            assertFalse(ImsEvents.selected(first))
            assertTrue(ImsEvents.selected(second))
        } finally { ImsEvents.stop() }
        assertFalse(ImsEvents.accepts(second))
        assertFalse(ImsEvents.selected(second))
        assertNull(ImsEvents.latest.value)
    }

    @Test fun partialServiceMessageIsAccurateAndMinimal() {
        val incident = ImsFailure(100_000L, SetupRoute.WIFI_TO_CELL, SetupCause.ERROR_UNSPECIFIED, 7200000L)
        val report = failed.copy(voice = Snapshot.parse("SIGNAL2 111010"),
            network = NetworkFindings(failures = listOf(incident)))
        val text = report.supportText(101_000)
        assertTrue(text.contains("VoWiFi работает"))
        assertTrue(text.contains("ERROR_UNSPECIFIED"))
        assertTrue(text.contains("повтор"))
        assertFalse(text.contains("не регистрируется"))
        assertEquals("", report.copy(volte = false).supportText(101_000))
        assertEquals("", report.copy(voice = Snapshot.parse("SIGNAL2 111100")).supportText(101_000))
        assertEquals("", report.supportText(100_000_000))
    }

    @Test fun retryEstimateExpiresExactlyAtDeadlineWithoutClaimingAnotherAttempt() {
        val incident = ImsFailure(100_000L, SetupRoute.LTE, SetupCause.SERVICE_OPTION_NOT_SUBSCRIBED, 5000L)
        val report = failed.copy(network = NetworkFindings(failures = listOf(incident)))
        assertTrue(report.supportText(104_999L).contains("Ориентировочный повтор"))
        val elapsed = report.supportText(105_000L)
        assertTrue(elapsed.contains("Расчётное время повтора прошло"))
        assertFalse(elapsed.contains("Ориентировочный повтор"))
        assertTrue(elapsed.contains("SERVICE_OPTION_NOT_SUBSCRIBED"))
        assertEquals(1L, retryDisplayDelay(60_001L, true))
        assertEquals(60_000L, retryDisplayDelay(60_000L, true))
        assertEquals(120_001L, retryDisplayDelay(120_001L, false))
        assertEquals(0L, retryDisplayDelay(0L, true))
        assertEquals(0L, retryDisplayDelay(-1L, false))
    }

    @Test fun retainedDelayIsSpecificAndDoesNotRestart() {
        val event = ImsFailure(1000, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED)
        val saved = listOf(event.copy(retryMs = 5000))
        fun restore(f: ImsFailure) = NetworkFindings(failures = listOf(f)).withSavedDelays(saved).failures.single()
        assertEquals(6000L, restore(event).retryAt())
        assertNull(restore(event.copy(at = 2000)).retryAt())
        assertNull(restore(event.copy(route = SetupRoute.WIFI_TO_CELL)).retryAt())
        assertTrue(NetworkFindings().withSavedDelays(saved).failures.isEmpty())
        assertNull(event.copy(at = Long.MAX_VALUE, retryMs = 50).retryAt())
    }

    @Test fun wifiAfterLteRecoveryNeverRevivesAWaitOrAnOperatorRequest() {
        val event = ImsFailure(100_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 13_111_000L)
        val read = NetworkFindings(lteSupported = true, failures = listOf(event.copy(retryMs = null)))
        fun report(saved: List<ImsFailure>, recovered: Long = 0L) =
            failed.copy(voice = Snapshot.parse("SIGNAL2 111010"),
                network = read.forMobileDisplay(saved, recovered, 102_000L))
        assertEquals(13_211_000L, report(listOf(event)).partialFailure(102_000L)?.retryAt())
        val newer = event.copy(at = 101_000L, route = SetupRoute.WIFI_TO_CELL, retryMs = null)
        for (superseded in listOf(report(listOf(event), 101_000L), report(listOf(event, newer)))) {
            assertTrue(superseded.network.lteSupported)
            assertNull(superseded.partialFailure(102_000L))
            assertEquals("", superseded.supportText(102_000L))
            assertFalse(superseded.copy(voice = failed.voice).supportText(102_000L).contains("ERROR_UNSPECIFIED"))
        }
        assertEquals(event, report(listOf(event, newer.copy(route = SetupRoute.WIFI))).partialFailure(102_000L))
        assertEquals(event, report(listOf(event), 99_999L).partialFailure(102_000L))
        val future = 102_001L
        val rolledBack = read.copy(lastLteSuccess = future)
            .forMobileDisplay(listOf(event, newer.copy(at = future)), future, 102_000L)
        assertEquals(event, rolledBack.recentLteFailures(102_000L).single())
        val latest = read.copy(failures = listOf(newer, event))
            .forMobileDisplay(listOf(event), event.at, 102_000L)
        assertEquals(newer, latest.recentLteFailures(102_000L).single())
        assertTrue(NetworkFindings().forMobileDisplay(listOf(event), 0L, 102_000L).failures.isEmpty())
    }

    @Test fun clearingHistoryAlsoHidesAnOldFailureFromTheCurrentSupportMessage() {
        val now = 100_000L
        val event = ImsFailure(now - 2_000L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 60_000L)
        val network = NetworkFindings(lteSupported = true, failures = listOf(event))
        fun report(cleared: Long) = failed.copy(voice = Snapshot.parse("SIGNAL2 111010"),
            network = network.forMobileDisplay(emptyList(), 0L, now, cleared))
        assertEquals("", report(event.at).supportText(now))
        assertTrue(report(now).network.lteSupported)
        assertNull(report(now).partialFailure(now))
        assertEquals(event, report(event.at - 1L).partialFailure(now))
        assertEquals(event, report(now + 1L).partialFailure(now))
    }

    @Test fun immediateDuplicateChecksWaitOnlyForRemainingTime() {
        assertEquals(0L, refreshWait(null, 5000))
        assertEquals(0L, refreshWait(10_000, 9000))
        assertEquals(6000L, refreshWait(1000, 5000))
        assertEquals(0L, refreshWait(1000, 11_000))
    }
}
