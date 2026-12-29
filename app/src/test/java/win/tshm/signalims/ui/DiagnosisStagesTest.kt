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
}
