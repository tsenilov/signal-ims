package win.tshm.signalims.control

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
internal class BootRestoreTest {
    private val first = Identity(10, 0, 100, false)
    private val second = Identity(11, 1, 200, true)
    private val lines = listOf(first, second)
    private val outcome = BootRecovery.Outcome(true, true, null,
        Record(Settings(true, false), Settings(true, true)))
    private val pending = lines.associateWith { outcome }
    private val live = Snapshot.parse("SIGNAL1 11110")
    private val current = { _: Identity, _: BootRecovery.Outcome -> ReadbackLine.CURRENT }

    @Test fun startupWaitsThenSeparatesAnUnloadedSimAndNeverReplaysTheMarkedOne() {
        val app = RuntimeEnvironment.getApplication()
        val plan = BootPlan(app)
        lines.forEach { plan.set(it, true) }
        val generation = plan.boot() + 1
        val due = plan.due(generation)
        assertNull(bootBatch(due, lines, false) { it == first })
        assertNull(bootBatch(due, listOf(first), false) { true })
        assertEquals(due, plan.due(generation))
        val batch = requireNotNull(bootBatch(due, lines + first, true) { it == first })
        assertEquals(listOf(first), batch.ready)
        assertEquals(mapOf(second to Notice(NoticeKind.LOADING)), batch.waiting)
        assertTrue(batch.missing.isEmpty())
        batch.ready.forEach { plan.mark(it, generation) }
        batch.waiting.forEach { (id, notice) -> plan.rememberResult(id.fileName, notice) }

        // Simulate process death just after the marker, before a response.
        val reloaded = BootPlan(app)
        assertEquals(NoticeKind.LOADING, reloaded.lastFor(second)?.notice?.kind)
        assertEquals(NoticeKind.UNVERIFIED, reloaded.lastFor(first)?.notice?.kind)
        val remaining = reloaded.due(generation)
        val again = requireNotNull(bootBatch(remaining, lines, true) { true })
        assertEquals(listOf(second), again.ready)
        val missing = requireNotNull(bootBatch(remaining, listOf(first), true) { true })
        assertTrue(missing.ready.isEmpty())
        assertEquals(setOf(second.fileName), missing.missing)
        assertEquals(due, reloaded.due(generation + 1))
    }

    @Test fun systemRestoredLineSurvivesItsPeersWifiFailureInEitherOrder() {
        for (active in listOf(lines, lines.reversed(), listOf(first))) {
            val plan = BootPlan(RuntimeEnvironment.getApplication())
            lines.forEach { plan.set(it, true) }
            val generation = plan.boot() + 1
            val restored = plan.confirmSystemProfiles(generation, active) { it == first }
            assertEquals(listOf(Notice(NoticeKind.SYSTEM_RESTORED, 1)), restored)
            assertEquals(setOf(second.fileName), plan.due(generation))
            plan.due(generation).forEach { plan.rememberResult(it, Notice(NoticeKind.NEED_WIFI)) }
            assertEquals(NoticeKind.SYSTEM_RESTORED, plan.lastFor(first)?.notice?.kind)
            assertEquals(NoticeKind.NEED_WIFI, plan.lastFor(second)?.notice?.kind)
            assertTrue(plan.confirmSystemProfiles(generation, active) { it == first }.isEmpty())
        }
    }

    @Test fun interruptedAttemptReplacesOldSuccessAndIsNeverRepeated() {
        val plan = BootPlan(RuntimeEnvironment.getApplication())
        plan.set(first, true)
        plan.rememberResult(first.fileName, Notice(NoticeKind.RESTORED))
        plan.mark(first, plan.boot() + 1)
        val reopened = BootPlan(RuntimeEnvironment.getApplication())
        assertEquals(NoticeKind.UNVERIFIED, reopened.lastFor(first)?.notice?.kind)
        assertFalse(first.fileName in reopened.due(plan.boot() + 1))
    }

    @Test fun partialReadFailureRetriesOnlyThatLineWithOneConnectionPerPass() {
        val messages = mutableMapOf<Identity, Notice>()
        val readings = mutableListOf<Identity>()
        var connections = 0
        val retry = readBootPass(pending, messages, current) { consume ->
            connections++
            consume { id ->
                readings += id
                if (id == first) error("no response")
                live
            }
            error("close failed")
        }
        assertEquals(1, connections)
        assertEquals(lines, readings)
        assertEquals(setOf(first), retry.keys)
        assertEquals(NoticeKind.READBACK_MISSING, messages[first]?.kind)
        assertEquals(NoticeKind.RESTORED, messages[second]?.kind)
        val last = readBootPass(retry, messages, current) { consume ->
            connections++
            consume { id -> readings += id; live }
        }
        assertTrue(last.isEmpty())
        assertEquals(2, connections)
        assertEquals(lines + first, readings)
        assertEquals(NoticeKind.RESTORED, messages[first]?.kind)
    }

    @Test fun unavailableOrReplacedLinesDoNotOpenAdbOrRetainTheirOldVoice() {
        val messages = lines.associateWith { outcome.notice(live) }.toMutableMap()
        val retry = readBootPass(pending, messages, { id, _ ->
            if (id == first) ReadbackLine.WAIT else ReadbackLine.CHANGED
        }) { fail("unexpected connection") }
        assertEquals(setOf(first), retry.keys)
        assertEquals(setOf(first), messages.keys)
        assertNull(messages[first]?.live?.registered)
    }

    @Test fun changesDuringTheFirstReadDiscardItAndPreventReadingTheNewSim() {
        val messages = mutableMapOf<Identity, Notice>()
        val reads = mutableListOf<Identity>()
        val retry = readBootPass(pending, messages, { _, _ ->
            if (reads.isEmpty()) ReadbackLine.CURRENT else ReadbackLine.CHANGED
        }) { consume -> consume { id -> reads += id; live } }
        assertEquals(listOf(first), reads)
        assertTrue(messages.isEmpty())
        assertTrue(retry.isEmpty())
    }

    @Test fun connectionFailureLeavesOnlyReadbacksPendingAndCancellationPropagates() {
        val messages = mutableMapOf<Identity, Notice>()
        val retry = readBootPass(pending, messages, current) { error("connection failed") }
        assertEquals(pending, retry)
        assertEquals(lines.toSet(), messages.keys)
        assertTrue(messages.values.all { it.kind == NoticeKind.READBACK_MISSING })
        assertThrows(CancellationException::class.java) {
            readBootPass(retry, messages, current) { consume -> consume { throw CancellationException() } }
        }
    }
}
