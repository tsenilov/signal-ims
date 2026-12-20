package win.tshm.signalims.control

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.ui.networkLabel
import win.tshm.signalims.ui.voiceTitle

class HandoverTest {
    @Test fun tabSelectionAndOrdinaryLaunchNeverScheduleAdb() = runBlocking {
        repeat(10) {
            followHandover({ 0L }, { fail("unexpected timer") }, false) { fail("unexpected ADB") }
        }
    }

    @Test fun realReturnAllowsOnlyOneFallback() = runBlocking {
        var time = 0L
        val samples = mutableListOf<Long>()
        followHandover({ time }, { time += it }, true) {
            samples.add(time)
            time += 8500
        }
        assertEquals(listOf(28000L), samples)
    }

    @Test fun confirmedOrRejectedRegistrationNeedsNoPolling() {
        val id = Identity(7, 0, -1, false)
        val rejected = LiveIms(id, false, null, null, 0, 1)
        assertFalse(missingCallback(true, rejected, id))
        assertFalse(missingCallback(true, rejected.copy(registered = true), id))
        assertTrue(missingCallback(false, rejected, id))
        assertTrue(missingCallback(true, rejected.copy(registered = null), id))
        assertTrue(missingCallback(true, rejected, id.copy(slot = 1)))
    }

    @Test fun rejectionFromBeforeWifiReturnedCannotSuppressTheFallback() {
        val id = Identity(7, 0, -1, false)
        val rejected = LiveIms(id, false, null, null, 1000, 5)
        assertTrue(missingCallback(true, rejected, id, after = 6))
        assertTrue(missingCallback(true, rejected.copy(registered = true), id, after = 6))
        assertFalse(missingCallback(true, rejected.copy(order = 7), id, after = 6))
        assertFalse(missingCallback(true, rejected.copy(order = 8, registered = true), id, after = 6))
    }

    @Test fun reopeningDetailsNeverRenewsAReadingOrMixesTwoSims() {
        val id = Identity(7, 0, -1, false)
        val second = Identity(8, 1, 21, true)
        val row = LineState(0, true, true, false, checkedAt = 1234L, voiceElapsed = 100L,
            voiceOrder = 8, confirmedPolicy = 3, nrMode = NrMode.Nsa, findings = NetworkFindings(true, lteAt = 1234L))
        val other = row.copy(slot = 1, wifiVoice = true, registered = true, nrMode = NrMode.Unknown)
        val state = ControlState(connected = true, connectPort = 12345, lines = mapOf(7 to row, 8 to other))
        repeat(5) {
            val now = 60_000L * (it + 1)
            val first = requireNotNull(state.cachedDiagnosis(id, id, null, now))
            assertEquals(NrMode.Nsa, first.nrMode)
            assertEquals(1234L, first.at)
            assertEquals(8L, first.order)
            assertTrue(first.network.noLteVoice)
            val success = requireNotNull(state.cachedDiagnosis(second, second, null, now))
            assertEquals(NrMode.Unknown, success.nrMode)
            assertEquals(2, success.voice?.confirmedVoice)
            assertFalse(success.network.any)
        }
        assertNull(state.cachedDiagnosis(id, id.copy(carrier = 42), null, 400L))
        assertNull(state.cachedDiagnosis(id, null, null, 400L))
        assertNull(state.cachedDiagnosis(id, id, LiveIms(id, true, Bearer.WIFI, true, 1234, 9), 400L))
        assertNull(state.cachedDiagnosis(id, id, null, 600_100L))
        assertNull(state.cachedDiagnosis(id, id, null, 200L, after = 8))
        assertNotNull(state.cachedDiagnosis(id, id, null, 200L, after = 7))
        for (invalid in listOf(state.copy(busy = true), state.copy(connected = false),
            state.copy(connectPort = null), state.copy(watching = 7), state.copy(searching = true))) {
            assertNull(invalid.cachedDiagnosis(id, id, null, 200L))
        }
        for (invalid in listOf(row.copy(confirmedPolicy = null), row.copy(registered = null),
            row.copy(volte = null), row.copy(vowifi = null), row.copy(profilePending = true),
            row.copy(pending = true), row.copy(blocked = NO_WIFI))) {
            assertNull(state.copy(lines = mapOf(7 to invalid)).cachedDiagnosis(id, id, null, 200L))
        }
        assertNull(VoicePolicy(1, false).confirmed)
        assertEquals(0, VoicePolicy(0, true).confirmed)
    }

    @Test fun stoppingTheScreenInvalidatesPreviousReadingsEvenOnFastResume() {
        val id = Identity(7, 0, -1, false)
        val before = VoiceStamp()
        val row = LineState(0, true, true, true, wifiVoice = true, confirmedPolicy = 3,
            checkedAt = before.at, voiceOrder = before.order, voiceElapsed = before.elapsed)
        val state = ControlState(connected = true, connectPort = 12345, lines = mapOf(7 to row))
        ImsEvents.start()
        ImsEvents.stop()
        ImsEvents.start()
        try {
            assertNull(state.cachedDiagnosis(id, id, null, before.elapsed, ImsEvents.stoppedAt))
            val after = VoiceStamp()
            val updated = state.copy(lines = mapOf(7 to row.copy(voiceOrder = after.order)))
            assertNotNull(updated.cachedDiagnosis(id, id, null, after.elapsed, ImsEvents.stoppedAt))
        } finally { ImsEvents.stop() }
    }

    @Test fun wakingAfterTheWindowDoesNotIssueALateQuery() = runBlocking {
        var time = 0L
        followHandover({ time }, { time += 60_000L }, true) { fail("Expired read after sleep") }
        assertEquals(60_000L, time)
    }

    @Test fun leavingTheScreenCancelsRemainingReads() = runBlocking {
        try {
            followHandover({ 0L }, { throw kotlinx.coroutines.CancellationException("screen left") }, true) {
                fail("No read after cancellation")
            }
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
    }

    @Test fun distinctTransportAndUnambiguousCodec() {
        val nr = Snapshot.parse("SIGNAL2 111001")
        assertEquals(4, nr.confirmedVoice)
        assertEquals("Голос по 5G", nr.voiceTitle())
        assertEquals(nr, Snapshot.parse(nr.encode()))
        assertEquals(0, nr.copy(registered = false).confirmedVoice)
        assertNull(Snapshot.parse("SIGNAL1 11101").nrVoice)
        for (invalid in listOf("SIGNAL2 11101", "SIGNAL2 111001\nSIGNAL1 111", "SIGNAL1 111111"))
            assertThrows(ControlError::class.java) { Snapshot.parse(invalid) }
    }

    @Test fun changingTransportDoesNotDiscardEdits() {
        val line = LineState(1,true,true,true,lteVoice = true)
        val next = line.withReadback(Snapshot.parse("SIGNAL2 111010"),null,true,0)
        assertNotNull(next.checkedAt)
        assertEquals(line.editBasis(), next.editBasis())
        assertNotEquals(line.editBasis(), next.copy(vowifi = false).editBasis())
    }

    @Test fun labelNeverCombinesConflictingFlags() {
        for (label in listOf(0,512,1024)) {
            val mask = networkLabel(7 or 4096 or 512, label)
            assertEquals(7 or 4096 or label, mask)
            assertNotNull(Plan.session(mask))
        }
        assertThrows(IllegalArgumentException::class.java) { networkLabel(7, 1536) }
    }

    @Test fun persistedReportsContainCodesInsteadOfDisplayText() {
        val live = Snapshot.parse("SIGNAL2 111010")
        for (kind in NoticeKind.entries) {
            val notice = Notice(kind, 2, live)
            assertEquals(notice, Notice.decode(notice.encode()))
            assertTrue(notice.render().startsWith("SIM 2"))
        }
        assertNull(Notice.decode("old localized report"))
        assertNull(Notice.decode("v1|CURRENT|2|SIGNAL1 abcd"))
        assertEquals(NoticeKind.WIFI_OFF, SettingIgnored("VoWiFi").notice().kind)
    }
}
