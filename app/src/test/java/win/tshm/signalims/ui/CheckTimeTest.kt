package win.tshm.signalims.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import win.tshm.signalims.control.*

class CheckTimeTest {
    @Test fun theDeadlineBelongsToTheTimeoutEvenWhenTheAnswerIsDispatchedFirst() {
        val start = 1_000L
        assertTrue(diagnosisOnTime(start, start + DIAGNOSIS_TIMEOUT_MS - 1L))
        assertFalse(diagnosisOnTime(start, start + DIAGNOSIS_TIMEOUT_MS))
        assertFalse(diagnosisOnTime(start, start + DIAGNOSIS_TIMEOUT_MS + 1L))
        assertFalse(diagnosisOnTime(start, start - 1L))
    }

    @Test fun ageClockWaitsForVisibleChanges() {
        assertEquals(60_000L, ageDelay(0))
        assertEquals(1L, ageDelay(59_999))
        assertEquals(59_999L, ageDelay(60_001))
        assertEquals(1L, ageDelay(3_599_999))
        assertEquals(3_600_000L, ageDelay(3_600_000))
        assertEquals(86_400_000L, ageDelay(86_400_000))
        assertEquals(Long.MAX_VALUE, ageDelay(-1))
    }

    @Test fun openDiagnosisExpiresWithoutRereadingTheSim() {
        assertEquals(ReadingAge.CURRENT, readingAge(120_000L))
        assertEquals(ReadingAge.PREVIOUS, readingAge(120_001L))
        assertEquals(ReadingAge.PREVIOUS, readingAge(1L, previousOnly = true))
        assertEquals(ReadingAge.PREVIOUS, readingAge(599_999L))
        assertEquals(ReadingAge.EXPIRED, readingAge(600_000L))
        assertEquals(ReadingAge.EXPIRED, readingAge(-1L))
        assertEquals(1L, diagnosisDelay(120_000L, 120_000L))
        assertEquals(1L, diagnosisDelay(4_000L, 599_999L))
        assertEquals(5L, diagnosisDelay(10_000L, 119_996L))
        assertEquals(60_000L, diagnosisDelay(600_000L, 600_000L))
    }

    @Test fun voiceDoesNotRenewTheSettingsOrRestoreATimedOutResult() {
        val id = Identity(1, 0, 100, true)
        val old = Diagnosis(3, true, true, null, false, false, at = 100L, order = 1L)
        val line = LineState(0, true, true, true, lteVoice = true, checkedAt = 600_100L, voiceOrder = 2L)
        val renewed = old.withVoice(id, line)
        assertEquals(ReadingAge.CURRENT, readingAge(600_100L - renewed.at))
        assertEquals(ReadingAge.EXPIRED, readingAge(600_100L - renewed.settingsAt))
        assertTrue(renewed.canReplace(renewed.copy(previousOnly = true), -1L))
        assertFalse(renewed.canReplace(null, 2L))
        assertFalse(old.canReplace(renewed, -1L))
        assertTrue(renewed.canReplace(null, 1L))
        assertNull(line.offlineDiagnosis(id))
        val offline = line.copy(offlineLive = true)
        assertNull(offline.offlineDiagnosis(id.copy(slot = 1)))
        val handover = requireNotNull(offline.offlineDiagnosis(id))
        assertEquals(1, handover.voice?.confirmedVoice)
        assertEquals(600_100L, handover.at)
        assertNull(handover.volte)
        assertNull(handover.vowifi)
        assertEquals(DiagnosticIssue.OFFLINE, handover.issue)
    }
}
