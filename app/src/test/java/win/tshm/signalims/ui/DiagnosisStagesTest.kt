package win.tshm.signalims.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class DiagnosisStagesTest {
    private val voice = Diagnosis(3, true, true, Snapshot.parse("SIGNAL2 110000"), false, false,
        order = 8, at = 100)
    private val full = voice.copy(network = NetworkFindings(true, historyAt = 980))

    @Test fun voiceIsVisibleWhileHistoryIsBlocked() = runBlocking {
        val visible = CompletableDeferred<Unit>()
        var history: Diagnosis? = null
        withTimeout(2000L) {
            assertTrue(readDiagnosis(0, { 1000L }, { publish ->
                publish(voice)
                visible.await()
                full
            }, { first, pending ->
                assertTrue(pending)
                assertEquals(voice, first)
                visible.complete(Unit)
            }, { history = it }))
        }
        assertEquals(full, history)
        assertEquals(980L, full.network.forCalls(1).historyOnly().historyAt)
    }

    @Test fun staleOrLateHistoryCannotReplaceVoice() = runBlocking {
        for (next in listOf(full.copy(order = 9), full.copy(settingsAt = 111), full, null)) {
            var elapsed = 1200L
            val visible = CompletableDeferred<Unit>()
            assertTrue(readDiagnosis(0, { elapsed }, { publish ->
                publish(voice)
                visible.await()
                if (next == full) elapsed = DIAGNOSIS_TIMEOUT_MS
                next
            }, { first, _ ->
                assertEquals(voice, first)
                visible.complete(Unit)
            }, { fail("Unexpected history") }))
        }
    }

    @Test fun leavingPageCancelsHistory() = runBlocking {
        val visible = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val session = launch {
            readDiagnosis(0, { 1000L }, { publish ->
                publish(voice)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }, { _, _ -> visible.complete(Unit) }, { fail("Unexpected history") })
        }
        withTimeout(2000L) { visible.await() }
        session.cancelAndJoin()
        assertTrue(stopped.isCompleted)
    }

    @Test fun previousHistoryIsOnlyATimeFromTheSameSubscription() {
        val id = Identity(14, 0, 7, false)
        val line = LineState(0, true, true, false, findings = full.network)
        val missed = unavailableHistory(id, id, line)
        assertTrue(missed.historyUnavailable)
        assertEquals(980L, missed.historyAt)
        assertFalse(missed.any)
        assertEquals(missed, missed.forCalls(3).historyOnly())
        assertNull(unavailableHistory(id, id.copy(carrier = 42), line).historyAt)
        assertNull(unavailableHistory(id, id, line.copy(slot = 1)).historyAt)
        assertNull(unavailableHistory(id, null, line).historyAt)
    }

    @Test fun interruptedHistoryKeepsFreshVoiceWithoutOldCodes() = runBlocking {
        val id = Identity(14, 0, 7, false)
        val early = voice.copy(network = unavailableHistory(id, id, null))
        var shown: Diagnosis? = null
        assertTrue(readDiagnosis(0, { 100L }, { publish ->
            publish(early)
            null
        }, { first, pending ->
            assertTrue(pending)
            shown = first
        }, { fail("Unexpected history") }))
        assertEquals(voice.voice, shown?.voice)
        assertEquals(true, shown?.network?.historyUnavailable)
    }

    @Test fun codeExpansionBelongsToOneSimUntilClose() {
        val first = Identity(14, 0, 7, false)
        val navigation = DiagnosisNavigation()
        navigation.open(first)
        navigation.codesFor(first).value = true
        assertFalse(navigation.codesFor(first.copy(carrier = 42)).value)
        assertTrue(navigation.codesFor(first).value)
        navigation.close()
        assertFalse(navigation.codesFor(first).value)
    }

    @Test fun ageAtOpeningUsesSecondsUntilTheFirstMinute() {
        assertNull(checkedSeconds(-1))
        assertNull(checkedSeconds(0))
        assertEquals(38L, checkedSeconds(38_914))
        assertEquals(59L, checkedSeconds(59_999))
        assertNull(checkedSeconds(60_000))
    }

    @Test fun previousHistoryCannotSupplyCodesForANewerVoiceEvent() {
        assertFalse(full.hasPreviousHistory(1000L))
        assertTrue(full.copy(at = 981L).hasPreviousHistory(1000L))
        assertTrue(full.hasPreviousHistory(979L))
        assertTrue(full.hasPreviousHistory(981L + FRESH_MS))
    }
}
