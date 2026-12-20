package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class ImsServicesTest {
    private val id = Identity(11, 1, 100, true)
    private val event = LiveIms(id, true, Bearer.CROSS_SIM, false, 100L, 3L, video = false, sms = true)
    private val report = Diagnosis(0, false, false, Snapshot(false, false, true), false, false, order = 4L)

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
