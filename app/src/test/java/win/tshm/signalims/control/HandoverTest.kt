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
