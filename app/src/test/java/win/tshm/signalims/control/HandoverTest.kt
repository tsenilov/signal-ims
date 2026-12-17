package win.tshm.signalims.control

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.ui.networkLabel
import win.tshm.signalims.ui.voiceTitle

class HandoverTest {
    @Test fun returnedWifiSamplesUntilConfirmedWithoutAddingReadLatency() = runBlocking {
        var time = 0L
        val samples = mutableListOf<Long>()
        followHandover({ time }, { time += it }, true) {
            samples.add(time)
            time += 1200
            samples.last() < 25_000
        }
        // On the Pixel the modem switched at about 25 seconds.
        assertEquals((3L..27L step 3L).map { it * 1000 }, samples)
    }

    @Test fun boundedWindowAndLighterScheduleOnNormalLaunch() = runBlocking {
        for (returned in listOf(false, true)) {
            var time = 0L
            val samples = mutableListOf<Long>()
            followHandover({ time }, { time += it }, returned) { samples.add(time); true }
            assertEquals(if (returned) 12 else 4, samples.size)
            assertEquals(if (returned) 36000L else 30000L, samples.last())
        }
    }

    @Test fun slowReadSkipsMissedTicksWithoutBursts() = runBlocking {
        var time = 0L
        val samples = mutableListOf<Long>()
        followHandover({ time }, { time += it }, true) {
            samples.add(time)
            time += 8500
            true
        }
        assertEquals(listOf(3000L, 15000L, 27000L), samples)
    }

    @Test fun wakingAfterTheWindowDoesNotIssueALateQuery() = runBlocking {
        var time = 0L
        followHandover({ time }, { time += 60_000L }, true) {
            fail("Expired read after sleep")
            true
        }
        assertEquals(60_000L, time)
    }

    @Test fun leavingTheScreenCancelsRemainingReads() = runBlocking {
        var samples = 0
        try {
            followHandover({ 0L }, { if (samples > 0) throw kotlinx.coroutines.CancellationException("screen left") }, true) {
                samples++
                true
            }
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(1, samples)
        }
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
