package win.tshm.signalims.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class VoiceEventTest {
    private val id = Identity(12, 1, 100, true)
    private val line = LineState(1, true, true, true, lteVoice = true, checkedAt = 1000L, voiceOrder = 1L)
    private val event = LiveIms(id, true, Bearer.WIFI, true, 46000L, 2L)
    private val wifi = OfflineReading(id, event.snapshot(0), event.observedAt, event.order)

    @Test fun unsuccessfulDiscoveryReactivatesTheLocalListenerForTheSameSelection() {
        val startup = ControlState(busy = true)
        val idle = startup.copy(busy = false)
        val reader = idle.copy(connected = true)
        val states = listOf(startup, startup, idle, idle, reader, reader.copy(busy = true))
        assertEquals(listOf(null, null, id, id, null, null), states.map { it.localListener(id) })
        assertNull(idle.localListener(null))
    }

    @Test fun startupHistorySurvivesConnectionUntilClosedAndDoesNotReopen() {
        val startup = ControlState(busy = true)
        val connected = ControlState(connected = true)
        assertTrue(startup.showLocalDetail(history = true, diagnosis = false, line = null))
        assertTrue(connected.showLocalDetail(history = true, diagnosis = false, line = line))
        assertFalse(connected.showLocalDetail(history = false, diagnosis = false, line = line))
        assertFalse(ControlState().showLocalDetail(history = false, diagnosis = false, line = null))
        assertFalse(connected.showLocalDetail(history = false, diagnosis = true, line = line))
        assertTrue(connected.showLocalDetail(history = false, diagnosis = true, line = null))
    }

    @Test fun incompleteRegistrationWaitsOnceForIdleAndSkipsSupersededEvents() = runBlocking {
        val incomplete = event.copy(voice = null)
        val busy = ControlState(connected = true, busy = true, lines = mapOf(id.subId to line))
        val idle = busy.copy(busy = false)
        val states = MutableStateFlow(busy)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { states.awaitVoiceConfirmation(incomplete) }
        assertFalse(pending.isCompleted)
        states.value = idle
        assertTrue(pending.await())
        val newer = idle.copy(lines = mapOf(id.subId to line.copy(voiceOrder = event.order + 1L)))
        assertFalse(flowOf(busy, newer, idle).awaitVoiceConfirmation(incomplete))
        assertFalse(flowOf(busy, ControlState(), idle).awaitVoiceConfirmation(incomplete))
        assertFalse(flowOf(idle).awaitVoiceConfirmation(incomplete.copy(identity = id.copy(slot = 0))))
    }

    @Test fun wifiKeepsTheMobileEstimateWithoutRevivingLiveFailureHints() {
        val failure = ImsFailure(3_000, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED, 7_200_000)
        val base = line.copy(availableVoice = 3, registered = false, lteVoice = false,
            findings = NetworkFindings(noLteVoice = true, failures = listOf(failure.copy(retryMs = null))))
        val shown = base.withEvent(id, event, wifi)
        assertFalse(shown.findings.any)
        assertEquals(2, shown.voiceSnapshot().confirmedVoice)
        fun retry(row: LineState, now: Long = event.observedAt) = row.mobileRetry(listOf(failure), 0L, now)
        assertEquals(failure, retry(shown))
        assertEquals(failure, retry(shown.forDisplay(800_000), 800_000))
        assertNull(retry(shown, 7_203_000))
        assertNull(retry(shown.copy(lteVoice = true)))
        assertNull(retry(shown.copy(volte = false)))
        assertNull(retry(shown.copy(availableVoice = 2)))
        assertNull(retry(shown.offline(null)))
        assertNull(retry(shown.copy(findings = NetworkFindings())))
        assertNull(shown.mobileRetry(listOf(failure), failure.at, event.observedAt))
    }

    @Test fun mobileCardNeverFallsBackToAnEarlierTimer() {
        val now = 100_000_000L
        val older = ImsFailure(now - 5_000, SetupRoute.LTE, SetupCause.OTHER, 60_000)
        val newer = older.copy(at = now - 1_000, route = SetupRoute.WIFI_TO_CELL, retryMs = null)
        val row = line.copy(availableVoice = 3, registered = false, lteVoice = false)
        fun retry(vararg errors: ImsFailure, success: Long? = null, saved: List<ImsFailure> = emptyList()) =
            row.copy(findings = NetworkFindings(failures = errors.toList(), lastLteSuccess = success))
                .mobileRetry(saved, 0L, now)
        assertEquals(older, retry(older, newer.copy(route = SetupRoute.WIFI)))
        assertNull(retry(older, newer))
        assertNull(retry(older, saved = listOf(newer)))
        assertNull(retry(older, newer.copy(retryMs = 1_000)))
        assertNull(retry(older, success = older.at))
        assertNull(retry(older.copy(at = now + 1)))
        assertNull(retry(older.copy(at = now - 86_400_001L, retryMs = 172_800_000L)))
        val transfer = newer.copy(retryMs = 5_000)
        assertEquals(transfer, retry(older, transfer))
    }

    @Test fun aLongOpenMainScreenStopsClaimingAnOldRouteWithoutChangingTheEditor() {
        assertSame(line, line.forDisplay(121_000L))
        val historical = line.forDisplay(121_001L)
        assertTrue(historical.previousOnly)
        assertEquals(0, historical.activeVoiceMask(false))
        assertTrue(historical.registered == true)
        assertEquals(line.editBasis(), historical.editBasis())
        for (now in listOf(999L, 601_000L)) {
            val hidden = line.forDisplay(now)
            assertNull(hidden.registered)
            assertEquals(0, hidden.voiceSnapshot().confirmedVoice)
            assertEquals(line.editBasis(), hidden.editBasis())
        }
        assertTrue(line.withEvent(id, event, wifi).forDisplay(46_001L).activeVoiceMask(false) == 2)
    }

    @Test fun mobileCardWithoutDebuggingHasTheSameFreshnessLimits() {
        val cell = event.copy(bearer = Bearer.CELL)
        val sample = OfflineReading(id, cell.snapshot(13), cell.observedAt, cell.order)
        val mobile = LineState(1, null, null, null).offline(sample)
        assertEquals(1, mobile.forDisplay(sample.at + FRESH_MS).activeVoiceMask(false))
        assertEquals(0, mobile.forDisplay(sample.at + FRESH_MS + 1L).activeVoiceMask(false))
        assertNull(mobile.forDisplay(sample.at + CACHE_MS).registered)
    }

    @Test fun diagnosisFollowsNewVoiceButNeverReadsDraftSwitches() {
        val report = Diagnosis(3, false, true, line.voiceSnapshot(), true, false, order = 1L)
        val changed = report.withVoice(id, line.withEvent(id, event, wifi))
        assertEquals(2, changed.voice?.confirmedVoice)
        assertEquals(46000L, changed.at)
        assertEquals(false, changed.volte)
        assertTrue(changed.restore)
        assertSame(changed, changed.withVoice(id, line))
        assertSame(report, report.withVoice(id.copy(slot = 0), line.withEvent(id, event, wifi)))
        val lost = changed.withVoice(id, line.copy(voiceOrder = 3, registered = false))
        assertEquals(0, lost.voice?.confirmedVoice)
    }

    @Test fun pendingDiagnosisCanFinishAtTheSameEventOrderOnlyOnce() {
        val report = Diagnosis(3, true, true, line.voiceSnapshot(), true, false, at = 1000L, order = 1L)
        val pending = report.withVoice(id, line.withEvent(id, event, null))
        assertEquals(event.order, pending.order)
        assertNull(pending.voice?.registered)
        assertEquals(1000L, pending.at)
        assertSame(pending, pending.withVoice(id, line))
        assertSame(pending, pending.withVoice(id.copy(slot = 0), line.withEvent(id, event, wifi)))
        val complete = pending.withVoice(id, line.withEvent(id, event, wifi))
        assertEquals(2, complete.voice?.confirmedVoice)
        assertEquals(event.observedAt, complete.at)
        assertSame(complete, complete.withVoice(id, line.withEvent(id, event, null)))
        assertSame(complete, complete.withVoice(id, line.copy(voiceOrder = event.order, registered = false)))

        val lost = event.copy(registered = false, bearer = null, voice = null, order = 3, observedAt = 47000L)
        val confirmed = OfflineReading(id, lost.snapshot(0), lost.observedAt, lost.order)
        val waiting = complete.withVoice(id, line.withEvent(id, lost, null))
        val failure = waiting.withVoice(id, line.withEvent(id, lost, confirmed))
        assertEquals(false, failure.voice?.registered)
        assertEquals(lost.observedAt, failure.at)
        assertSame(failure, failure.withVoice(id, line.withEvent(id, event, wifi)))
    }

    @Test fun diagnosisReturnsDifferentHintsForPartialReads() {
        val report = Diagnosis(null, null, null, null, false, false)
        val hints = DiagnosticIssue.entries.map { report.copy(issue = it).advice() }
        assertFalse(hints.any { it.isNullOrBlank() })
        assertEquals(DiagnosticIssue.entries.size, hints.distinct().size)
    }

    @Test fun lateWifiUpdatesVoiceWithoutChangingSettings() {
        val result = line.withEvent(id, event, wifi)
        assertEquals(2, result.activeVoiceMask(false))
        assertEquals(line.editBasis(), result.editBasis())
        assertEquals(46000L, result.checkedAt)
    }

    @Test fun lostRegistrationImmediatelyHidesPreviousRoute() {
        val active = line.withEvent(id, event, wifi)
        for (state in listOf(null, false)) {
            val lost = event.copy(registered = state, bearer = null, voice = null, observedAt = 47000L, order = 3L)
            assertEquals(0, active.withEvent(id, lost, null).activeVoiceMask(false))
            assertEquals(0, active.withEvent(id, lost, wifi).activeVoiceMask(false))
            val fresh = OfflineReading(id, lost.snapshot(0), lost.observedAt, lost.order)
            assertEquals(state, active.withEvent(id, lost, fresh).registered)
        }
    }

    @Test fun rejectAnotherSimAndOlderEvents() {
        assertSame(line, line.withEvent(id.copy(carrier = 123), event, wifi))
        assertSame(line, line.withEvent(id, event.copy(observedAt = 100, order = 0), wifi))
        assertEquals(0, line.withEvent(id, event, wifi.copy(id = id.copy(slot = 0))).activeVoiceMask(false))
    }

    @Test fun delayedAdbCannotRestoreWifiAfterLoss() {
        val start = VoiceStamp()
        val loss = VoiceStamp()
        val unregistered = event.copy(registered = false, voice = null, bearer = null,
            observedAt = start.at, order = loss.order)
        val delayed = line.withReadback(Snapshot.parse("SIGNAL2 111010"), null, true, 3, start)
        val guarded = delayed.guardVoice(id, line, unregistered)
        assertEquals(0, guarded.activeVoiceMask(false))
        assertEquals(line.checkedAt, guarded.checkedAt)
        val result = guarded.withEvent(id, unregistered,
            OfflineReading(id, unregistered.snapshot(0), start.at, loss.order))
        assertEquals(false, result.registered)
        assertEquals(0, result.activeVoiceMask(false))
        assertEquals(delayed.editBasis(), result.editBasis())
        assertSame(delayed, delayed.guardVoice(id, line, unregistered.copy(identity = id.copy(subId = 99))))
    }

    @Test fun callbackOrderWinsEvenWhenClockMovesBackwards() {
        val other = event.copy(observedAt = 999, order = 3)
        val reading = wifi.copy(at = 999, order = 3)
        assertEquals(2, line.withEvent(id, other, reading).activeVoiceMask(false))
        assertEquals(0, line.withEvent(id, other, reading.copy(order = 2)).activeVoiceMask(false))
        assertSame(line, line.withEvent(id, event.copy(order = 1), wifi))
    }

    @Test fun timestampsSurviveTransportChangesButNeverMoveToAnotherSim() {
        val times = CheckTimes()
        val second = id.copy(carrier = 13)
        times.record(id, 1000)
        times.record(id, 27000)
        assertEquals(27000L, times.latest(id, 1000))
        assertEquals(27000L, times.latest(id, null))
        assertNull(times.latest(second, null))
        times.record(second, 4000)
        times.retain(listOf(second))
        assertNull(times.latest(id, null))
        assertEquals(4000L, times.latest(second, null))
    }

    @Test fun registeringDoesNotAdvanceTimeOrClaimVoice() {
        val pending = event.copy(registered = null)
        val reading = wifi.copy(snapshot = pending.snapshot(0))
        for (result in listOf(line.offline(reading), line.withEvent(id, pending, reading))) {
            assertEquals(line.checkedAt, result.checkedAt)
            assertEquals(0, result.activeVoiceMask(false))
        }
    }

    @Test fun sameCellEventCanResolveItsUnknownRouteOnceWithoutRenewingTheReading() {
        val signal = event.copy(bearer = Bearer.CELL)
        fun sample(network: Int) = line.offline(OfflineReading(id, signal.snapshot(network), signal.observedAt, signal.order))
        val unknown = requireNotNull(sample(0).offlineDiagnosis(id)).copy(previousOnly = true)
        for ((network, mask) in listOf(13 to 1, 20 to 4)) {
            val route = sample(network)
            val refined = unknown.withVoice(id, route)
            assertEquals(mask, refined.voice?.confirmedVoice)
            assertEquals(unknown.at, refined.at)
            assertEquals(unknown.order, refined.order)
            assertTrue(refined.previousOnly)
            assertEquals(0L, refined.settingsAt)
            assertNull(refined.voice?.volte)
            assertNull(refined.voice?.vowifi)
            assertSame(refined, refined.withVoice(id, sample(0)))
            assertSame(refined, refined.withVoice(id, sample(if (network == 13) 20 else 13)))
            assertSame(unknown, unknown.withVoice(id.copy(subId = 99), route))
            assertSame(unknown, unknown.withVoice(id.copy(carrier = 55), route))
            assertSame(unknown, unknown.withVoice(id, route.copy(checkedAt = signal.observedAt + 1)))
            assertSame(unknown, unknown.withVoice(id, route.copy(voiceOrder = 1L)))
            assertSame(unknown, unknown.withVoice(id, route.copy(offlineLive = false)))
            assertSame(unknown, unknown.withVoice(id, route.copy(wifiVoice = true)))
        }
    }

    @Test fun lateOfflineReadMayNotReplaceANewerEventEvenWithALaterWallClock() {
        val sample = line.offline(OfflineReading(id, event.copy(bearer = Bearer.CELL).snapshot(0), event.observedAt, 5))
        val current = requireNotNull(sample.offlineDiagnosis(id))
        val late = sample.copy(voiceOrder = 4, checkedAt = event.observedAt + 1, lteVoice = true)
        assertFalse(requireNotNull(late.offlineDiagnosis(id)).newerOfflineThan(current))
        assertSame(current, current.withVoice(id, late))
        assertSame(current, current.withVoice(id, sample.copy(registered = false)))
        val negative = current.copy(voice = Snapshot(null, null, false))
        assertSame(negative, negative.withVoice(id, sample.copy(lteVoice = true)))
        val legacy = current.copy(offlineEventOrder = 0)
        assertSame(legacy, legacy.withVoice(id, sample.copy(lteVoice = true)))
    }
}
