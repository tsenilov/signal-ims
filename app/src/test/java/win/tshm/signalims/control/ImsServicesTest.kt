package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class ImsServicesTest {
    private val id = Identity(11, 1, 100, true)
    private val event = LiveIms(id, true, Bearer.CROSS_SIM, false, 100L, 3L, video = false, sms = true)
    private val report = Diagnosis(0, false, false, Snapshot(false, false, true), false, false, order = 4L)

    @Test fun newFrameworkRouteSupersedesSmsAndVideoButKeepsTheSettingsTime() {
        val wifi = Snapshot.parse("SIGNAL2 111010")
        val previous = report.copy(voice = wifi, at = 100L, settingsAt = 100L, previousOnly = true,
            serviceSample = serviceSample("CAP1 101", id, 4L, wifi),
            services = ImsServices(false, false, true), network = NetworkFindings(true))
        val next = event.copy(bearer = Bearer.CELL, order = 5L, voice = true, observedAt = 300L,
            elapsed = 200L, video = true, sms = false)
        val current = OfflineReading(id, next.snapshot(13), 300L, 5L)
        val fresh = requireNotNull(previous.withFrameworkReading(id, next, current, 210L))
        assertEquals(1, fresh.voice?.confirmedVoice)
        assertEquals(100L, fresh.settingsAt)
        assertEquals(300L, fresh.at)
        assertFalse(fresh.previousOnly)
        assertFalse(fresh.network.any)
        assertNull(fresh.serviceSample)
        assertEquals(ImsServices(), fresh.withServices(id, null).services)
        assertEquals(ImsServices(false, true, false), fresh.withServices(id, next).services)
    }

    @Test fun mixedIncompleteOrStaleEventsCannotReplaceTheDirectReading() {
        val next = event.copy(order = 6, elapsed = 100L)
        val current = OfflineReading(id, next.snapshot(0), next.observedAt, next.order)
        for (invalid in listOf(next.copy(order = 4), next.copy(registered = null), next.copy(voice = null),
                next.copy(identity = id.copy(slot = 0)), next.copy(bearer = Bearer.OTHER),
                next.copy(bearer = Bearer.CELL, voice = true))) {
            assertNull(report.withFrameworkReading(id, invalid, current, 200L))
        }
        assertNull(report.withFrameworkReading(id, next, current.copy(at = 99L), 200L))
        assertNull(report.withFrameworkReading(id, next, current.copy(id = id.copy(carrier = 2)), 200L))
        assertNull(report.withFrameworkReading(id, next, current, 99L))
        assertNull(report.withFrameworkReading(id, next, current, 120101L))
        val loss = next.copy(registered = false, bearer = null, voice = null)
        assertEquals(false, report.withFrameworkReading(id, loss,
            current.copy(snapshot = loss.snapshot(0)), 200L)?.voice?.registered)
    }

    @Test fun pendingSetupLookupBypassesBothCachesUntilReadOrLteRecovery() {
        val pending = NetworkFindings(retryLookupPending = true, failures = listOf(
            ImsFailure(1900L, SetupRoute.LTE, SetupCause.ERROR_UNSPECIFIED)))
        val line = LineState(id.slot, true, true, true, wifiVoice = true, checkedAt = 2000L,
            voiceElapsed = 1000L, voiceOrder = 10L, settingsAt = 2000L, settingsOrder = 10L,
            confirmedPolicy = 3, findings = pending)
        fun state(row: LineState) = ControlState(connected = true, connectPort = 12345,
            lines = mapOf(id.subId to row))
        val initial = state(line)
        assertNull(initial.cachedDiagnosis(id, id, null, 1400L))
        assertNull(state(line.copy(registered = false)).cachedDiagnosis(id, id, null, 1400L))
        val recovered = state(line.copy(wifiVoice = false, lteVoice = true))
        val lte = requireNotNull(recovered.cachedDiagnosis(id, id, null, 1400L))
        val wifi = event.copy(bearer = Bearer.WIFI, voice = true, order = 11L, observedAt = 2200L, elapsed = 1200L)
        val cell = wifi.copy(bearer = Bearer.CELL)
        fun read(e: LiveIms, tech: Int) = OfflineReading(id, e.snapshot(tech), e.observedAt, e.order)
        assertNull(lte.withFrameworkReading(id, wifi, read(wifi, 0), 1400L))
        val settings = requireNotNull(initial.settingsForEvent(id, id, cell, 9L, 2400L))
        assertNull(settings.withFrameworkReading(id, cell, read(cell, 20), 1400L))
        assertNotNull(settings.withFrameworkReading(id, cell, read(cell, 13), 1400L))
        // A completed lookup with no matching delay must not force another read.
        val done = state(line.copy(findings = pending.copy(retryLookupPending = false)))
        assertNotNull(done.cachedDiagnosis(id, id, null, 1400L))
        assertNotNull(done.settingsForEvent(id, id, wifi, 9L, 2400L)
            ?.withFrameworkReading(id, wifi, read(wifi, 0), 1400L))
    }

    @Test fun returnOfWifiCanShowAnEventWhichBeatTheFullRead() {
        val start = VoiceStamp(10L, 2000L, 1000L)
        val wifi = event.copy(bearer = Bearer.WIFI, voice = true, order = 11L, observedAt = 2200L, elapsed = 1200L)
        val line = LineState(id.slot, null, null, null)
            .withReadback(Snapshot(true, true, true, lteVoice = true), null, true, 3, start)
            .copy(confirmedPolicy = 3)
            .guardVoice(id, null, wifi)
        assertNull(line.registered)
        val state = ControlState(connected = true, connectPort = 12345, lines = mapOf(id.subId to line))
        assertNull(state.cachedDiagnosis(id, id, wifi, 1400L, 9L))
        val prior = requireNotNull(state.settingsForEvent(id, id, wifi, 9L, 2400L))
        val report = requireNotNull(prior.withFrameworkReading(id, wifi,
            OfflineReading(id, wifi.snapshot(0), wifi.observedAt, wifi.order), 1400L))
        assertEquals(2, report.voice?.confirmedVoice)
        assertEquals(true, report.volte)
        assertEquals(2000L, report.settingsAt)
        assertEquals(2200L, report.at)
        assertNull(state.settingsForEvent(id, id, wifi, 10L, 2400L))
        assertNull(state.settingsForEvent(id, id, wifi, 9L, 602000L))
        assertNull(state.settingsForEvent(id, id.copy(carrier = 42), wifi, 9L, 2400L))
        assertNull(state.settingsForEvent(id, id, wifi.copy(order = 10L), 9L, 2400L))
        assertNull(state.copy(busy = true).settingsForEvent(id, id, wifi, 9L, 2400L))
    }

    @Test fun offlineRefreshCannotMakeALongExpiredCallbackCurrent() {
        val tap = VoiceStamp(20L, 700_000L, 680_000L)
        val old = OfflineReading(id, event.snapshot(0), event.observedAt, event.order)
        val measured = tap.measuredVoice(old)
        assertEquals(event.order, measured.order)
        assertEquals(event.observedAt, measured.at)
        assertTrue(tap.at - measured.at >= CACHE_MS)
        assertEquals(tap, tap.measuredVoice(null))
        assertEquals(tap.order, tap.measuredVoice(old.copy(order = 0L)).order)
    }

    @Test fun crossSimIsARegistrationRouteIndependentOfVoiceAndUserSettings() {
        assertEquals(ImsServices(true, false, true), report.withServices(id, event).services)
        assertEquals(0, event.copy(voice = true).snapshot(13).confirmedVoice)
        assertEquals(ImsServices(false, true, false), report.withServices(id,
            event.copy(bearer = Bearer.WIFI, video = true, sms = false)).services)
        assertEquals(ImsServices(false, null, null), report.withServices(id,
            event.copy(bearer = Bearer.CELL, video = null, sms = null)).services)
    }

    @Test fun refuseOtherSubscriptionsUnconfirmedAndConflictingEvents() {
        val known = report.withServices(id, event)
        for (invalid in listOf(null, event.copy(identity = Identity(12, 1, 100, true)),
            event.copy(order = 5L), event.copy(registered = false), event.copy(registered = null),
            event.copy(bearer = Bearer.OTHER))) {
            assertEquals(ImsServices(), known.withServices(id, invalid).services)
        }
        for (invalid in listOf(null, Snapshot(false, false, false), Snapshot(false, false, true, true)))
            assertEquals(ImsServices(), known.copy(voice = invalid).withServices(id, event).services)
    }

    @Test fun offlineRequiresAnAcceptedEventRatherThanGenericRegistration() {
        val offline = report.copy(issue = DiagnosticIssue.OFFLINE)
        val wifi = event.copy(bearer = Bearer.WIFI)
        assertEquals(ImsServices(), offline.withServices(id, wifi).services)
        assertEquals(ImsServices(), offline.withServices(id, event).services)
        val verified = offline.copy(offlineEventOrder = event.order)
        assertEquals(ImsServices(), verified.withServices(id, wifi).services)
        assertEquals(ImsServices(), verified.withServices(id, event.copy(order = 2L)).services)
        assertEquals(ImsServices(true, false, true), verified.withServices(id, event).services)
    }

    @Test fun preferenceModesStayIndependentAndDoNotChangeLegacySnapshot() {
        val output = "WFC1 02\r\nSIGNAL2 111100"
        assertEquals(CallingModes(0, 2), CallingModes.parse(output))
        assertEquals(1, Snapshot.parse(output).confirmedVoice)
        assertEquals(CallingModes(null, 1), CallingModes.parse("WFC1 ?1"))
        assertEquals(CallingModes(2, null), CallingModes.parse("WFC1 2?"))
        for (bad in listOf("SIGNAL1 111", "WFC1 11\nWFC1 01", "WFC1 23", "WFC1 -1", "WFC1 000"))
            assertEquals(CallingModes(), CallingModes.parse(bad))
    }

    @Test fun directDetailsWorkWithoutCallbacksAndExpireWithTheirVoiceReading() {
        val wifi = Snapshot.parse("SIGNAL2 111010")
        val sample = requireNotNull(serviceSample("CAP1 101", id, 4L, wifi))
        val read = report.copy(voice = wifi, serviceSample = sample)
        assertEquals(ImsServices(false, false, true), read.withServices(id, null).services)
        assertEquals(ImsServices(), read.copy(order = 5L).withServices(id, null).services)
        assertEquals(ImsServices(), read.copy(issue = DiagnosticIssue.OFFLINE).withServices(id, null).services)
        assertEquals(ImsServices(), read.copy(voice = wifi.copy(registered = false)).withServices(id, null).services)
        assertEquals(ImsServices(), read.withServices(id.copy(subId = 99), null).services)
        assertEquals(ImsServices(), read.withServices(id, event).services)
        assertEquals(ImsServices(), read.withServices(id, event.copy(bearer = Bearer.WIFI, order = 5)).services)
        val partial = serviceSample("CAP1 1?1", id, 4L, wifi)
        assertEquals(ImsServices(false, null, true), read.copy(serviceSample = partial).withServices(id, null).services)
    }

    @Test fun ambiguousTransportAndMalformedCapabilitiesAreNotEvidence() {
        val lte = Snapshot.parse("SIGNAL2 111100")
        for (row in listOf("CAP1 101", "CAP1 001\nCAP1 001", "CAP1 201", "CAP1 02?", "CAP1 0", ""))
            assertNull(serviceSample(row, id, 1, lte))
        assertNull(serviceSample("CAP1 001", id, 1, lte.copy(wifiVoice = true)))
        assertNull(serviceSample("CAP1 001", id, 1, lte.copy(registered = false)))
        assertNull(serviceSample("CAP1 001", id, 0, lte))
        assertEquals(0, lte.serviceTech())
        assertEquals(3, Snapshot.parse("SIGNAL2 111001").serviceTech())
    }

    @Test fun cachedModesBelongToTheirSubscription() {
        val line = LineState(id.slot, true, false, true, checkedAt = 50L, voiceOrder = 4L,
            voiceElapsed = 30L, homeMode = 0, roamingMode = 1)
        assertEquals(CallingModes(0, 1), line.recentDiagnosis(id, null, 31L, 3)?.modes)
        assertNull(line.recentDiagnosis(Identity(12, 0, 100, false), null, 31L, 3))
    }
}
