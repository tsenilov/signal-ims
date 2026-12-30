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

    @Test fun delayedSecondLineJoinsTheSameConnectionOnlyAfterFirstLine() {
        val due = lines.map { it.fileName }.toSet()
        for (initial in listOf(lines, listOf(first))) {
            var refreshed = 0
            val it = bootBatch(due, initial) { it == first }.candidates {
                refreshed++
                bootBatch(due, lines) { true }
            }.iterator()
            assertEquals(first, it.next())
            assertEquals(0, refreshed)
            assertEquals(second, it.next())
            assertFalse(it.hasNext())
            assertEquals(1, refreshed)
        }
        val original = bootBatch(due, listOf(first)) { true }
        val replacement = second.copy(subId = 99)
        assertEquals(listOf(first), original.candidates {
            bootBatch(setOf(replacement.fileName), listOf(replacement)) { true }
        }.toList())
        assertEquals(lines, bootBatch(due, lines) { true }.candidates { error("unexpected refresh") }.toList())
    }

    @Test fun bootRequestStartsWithoutFixedDelayAndKeepsLateRecoveryWindow() {
        val spec = bootRequest(19).workSpec
        assertEquals(19, spec.input.getInt("boot", -1))
        assertEquals(0L, spec.initialDelay)
        assertTrue(spec.expedited)
        assertEquals(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(10_000L, spec.backoffDelayDuration)
        val due = setOf(first.fileName)
        val offsets = mutableListOf(0L)
        while (retryBoot(offsets.lastIndex, due)) {
            check(offsets.size < 10)
            offsets += offsets.last() + (spec.backoffDelayDuration shl offsets.lastIndex)
        }
        assertEquals(listOf(0L, 10_000L, 30_000L, 70_000L, 150_000L, 310_000L, 630_000L), offsets)
    }

    @Test fun readinessWaitIsBoundedToFirstWorkerAndNeverPollsCallsOrPairing() {
        for (reason in NoticeKind.entries) {
            val delays = (0..5).mapNotNull { readinessDelay(0, it, reason) }
            if (reason in listOf(NoticeKind.LOADING, NoticeKind.MISSING_SIM, NoticeKind.NEED_WIFI))
                assertEquals(listOf(1500L, 2500L, 4000L), delays)
            else assertTrue(delays.isEmpty())
            assertNull(readinessDelay(1, 0, reason))
        }
    }

    @Test fun connectionErrorsDoNotHideAWaitingOrMissingPeer() {
        val due = lines.map { it.fileName }.toSet()
        val missing = bootBatch(due, listOf(first)) { true }.reasons(NoticeKind.NO_ADB)
        assertEquals(NoticeKind.NO_ADB, missing[first.fileName])
        assertEquals(NoticeKind.MISSING_SIM, missing[second.fileName])
        val loading = bootBatch(due, lines) { it == second }.reasons(NoticeKind.NEED_WIFI)
        assertEquals(NoticeKind.LOADING, loading[first.fileName])
        assertEquals(NoticeKind.NEED_WIFI, loading[second.fileName])
    }

    @Test fun stableLinesUseTheExistingConnectionAndOnlyIncompleteLinesNeedAnotherPass() {
        val stable = pending.mapValues { it.value.copy(restart = false) }
        val messages = mutableMapOf<Identity, Notice>()
        val reads = mutableListOf<Identity>()
        val retry = initialReadback(stable, messages, current) { id ->
            reads += id
            if (id == first) live else null
        }
        assertEquals(lines, reads)
        assertEquals(setOf(second), retry?.keys)
        assertEquals(NoticeKind.RESTORED, messages[first]?.kind)
        assertEquals(NoticeKind.READBACK_MISSING, messages[second]?.kind)
        assertTrue(initialReadback(stable, messages, current) { live }!!.isEmpty())
    }

    @Test fun evenOneRestartDefersBothReadsUntilTheModemSettles() {
        val mixed = pending + (first to outcome.copy(restart = false))
        val messages = mutableMapOf<Identity, Notice>()
        assertNull(initialReadback(mixed, messages, current) { error("premature read") })
        assertTrue(messages.isEmpty())
    }

    @Test fun startupSeparatesAnUnloadedSimImmediatelyAndNeverReplaysTheMarkedOne() {
        val app = RuntimeEnvironment.getApplication()
        val plan = BootPlan(app)
        lines.forEach { plan.set(it, true) }
        val generation = plan.boot() + 1
        val due = plan.due(generation)
        assertEquals(listOf(first), bootBatch(due, lines) { it == first }.ready)
        assertEquals(listOf(first), bootBatch(due, listOf(first)) { true }.ready)
        assertEquals(due, plan.due(generation))
        val batch = bootBatch(due, lines + first) { it == first }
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
        val again = bootBatch(remaining, lines) { true }
        assertEquals(listOf(second), again.ready)
        val missing = bootBatch(remaining, listOf(first)) { true }
        assertTrue(missing.ready.isEmpty())
        assertEquals(setOf(second.fileName), missing.missing)
        assertEquals(due, reloaded.due(generation + 1))
    }

    private fun nextBoot(): BootPlan {
        val app = RuntimeEnvironment.getApplication()
        val plan = BootPlan(app)
        lines.forEach { plan.set(it, true) }
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT,
            plan.boot() + 1)
        return plan
    }

    @Test fun lateEsimSharesRetryLimitAndEarlierResultSurvivesProcessRestart() {
        val plan = nextBoot()
        val generation = plan.boot()
        plan.mark(first, generation)
        val restored = outcome.notice(live)
        plan.finish(generation, mapOf(first to restored), emptySet(), retry = true) { ReadbackLine.CURRENT }
        val fresh = BootPlan(RuntimeEnvironment.getApplication())
        assertNull(fresh.lastResult())
        assertEquals(restored, fresh.lastFor(first)?.notice)
        val remaining = fresh.due(generation)
        assertTrue(retryBoot(4, remaining))
        assertTrue(retryBoot(5, remaining))
        assertFalse(retryBoot(6, remaining))
        assertEquals(listOf(second), bootBatch(remaining, lines) { true }.ready)
        fresh.mark(second, generation)
        assertFalse(retryBoot(1, fresh.due(generation)))
        fresh.finish(generation, mapOf(second to restored), emptySet(), lines) { ReadbackLine.CURRENT }
        assertEquals(listOf(1, 2).map { restored.copy(slot = it).render() }, fresh.lastResult()?.lines())
    }

    @Test fun finalTransportFailureDoesNotReplaceAbsentOrLoadingSim() {
        for (reason in listOf(NoticeKind.NEED_WIFI, NoticeKind.NEED_DEBUG, NoticeKind.NO_ADB)) {
            val plan = nextBoot()
            val active = listOf(first)
            val batch = bootBatch(plan.due(plan.boot()), active) { true }
            plan.finish(plan.boot(), batch.failures(reason), batch.missing, active) { ReadbackLine.CURRENT }
            assertEquals(reason, plan.lastFor(first)?.notice?.kind)
            assertEquals(NoticeKind.MISSING_SIM, plan.lastFor(second)?.notice?.kind)
            assertEquals(2, plan.lastResult()?.lines()?.size)
            val mixed = bootBatch(plan.due(plan.boot()), lines) { it == first }
            assertEquals(NoticeKind.LOADING, mixed.failures(reason)[second]?.kind)
        }
    }

    @Test fun disabledDuringDiscoveryOrDifferentBootCannotPublish() {
        val plan = nextBoot()
        val generation = plan.boot()
        val due = plan.due(generation)
        plan.finish(generation - 1, emptyMap(), due, lines) { ReadbackLine.CURRENT }
        assertNull(plan.lastResult())
        lines.forEach { plan.set(it, false) }
        plan.finish(generation, emptyMap(), due, lines) { ReadbackLine.CURRENT }
        assertNull(plan.lastResult())
        lines.forEach { assertNull(plan.lastFor(it)) }
    }

    @Test fun bothSystemProfilesAreRecordedSilently() {
        val plan = nextBoot()
        val notices = plan.confirmSystemProfiles(plan.boot(), lines) { true }
        assertFalse(notices.needsBootNotification())
        plan.finish(plan.boot(), emptyMap(), emptySet(), lines) { ReadbackLine.CURRENT }
        assertEquals(notices.map { it.render() }, plan.lastResult()?.lines())
        assertTrue(plan.due(plan.boot()).isEmpty())
    }

    @Test fun revokedPermissionStopsCallCheckAndSubscriptionReads() {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.READ_PHONE_STATE)
        assertEquals(NoticeKind.NO_PERMISSION, assertThrows(ControlError::class.java) { app.idle() }.kind)
        assertEquals(NoticeKind.NO_PERMISSION, assertThrows(ControlError::class.java) { app.activeLines() }.kind)
        assertNull(app.appliedConfig(first.subId))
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

    @Test fun finalWaitOrFailureDropsRegistrationButPreservesSwitchEvidenceAndPeer() {
        val app = RuntimeEnvironment.getApplication()
        val plan = BootPlan(app)
        val messages = lines.associateWith { outcome.notice(live) }
        for (fail in listOf(false, true)) {
            lines.forEach { plan.set(it, true); plan.mark(it, plan.boot()) }
            plan.finish(plan.boot(), messages, emptySet()) { id ->
                if (id == second) ReadbackLine.CURRENT
                else if (fail) error("subscription service restarting")
                else ReadbackLine.WAIT
            }
            val saved = BootPlan(app)
            assertEquals(Notice(NoticeKind.RESTORED, live = Snapshot(true, true, null)), saved.lastFor(first)?.notice)
            assertEquals(outcome.notice(live), saved.lastFor(second)?.notice)
            assertEquals(listOf(
                saved.lastFor(first)!!.notice.copy(slot = 1).render(),
                saved.lastFor(second)!!.notice.copy(slot = 2).render()
            ), saved.lastResult()?.lines())
        }
    }

    @Test fun finalReplacementSuppressesErrorsAndLoadingForOldSim() {
        val plan = BootPlan(RuntimeEnvironment.getApplication())
        lines.forEach { plan.set(it, true) }
        plan.mark(first, plan.boot())
        val messages = mapOf(first to Notice(NoticeKind.CONFLICT), second to Notice(NoticeKind.LOADING))
        plan.finish(plan.boot(), messages, emptySet()) { ReadbackLine.CHANGED }
        assertEquals(NoticeKind.UNVERIFIED, plan.lastFor(first)?.notice?.kind)
        assertNull(plan.lastFor(second))
        assertNull(plan.lastResult())
    }

    @Test fun cancellationWhileValidatingSecondSimCannotPublishHalfAReport() {
        val plan = BootPlan(RuntimeEnvironment.getApplication())
        lines.forEach { plan.set(it, true); plan.mark(it, plan.boot()) }
        assertThrows(CancellationException::class.java) {
            plan.finish(plan.boot(), lines.associateWith { outcome.notice(live) }, emptySet()) { id ->
                if (id == second) throw CancellationException()
                ReadbackLine.CURRENT
            }
        }
        lines.forEach { assertEquals(NoticeKind.UNVERIFIED, plan.lastFor(it)?.notice?.kind) }
        assertNull(plan.lastResult())
    }

    @Test fun manualReenrollmentInvalidatesTheOldWorkerEvenWithIdenticalJournals() {
        val plan = BootPlan(RuntimeEnvironment.getApplication())
        val generation = plan.boot()
        plan.set(first, true)
        plan.mark(first, generation)
        assertTrue(plan.ownsAttempt(first, generation))
        plan.set(first, false)
        plan.set(first, true)
        assertFalse(plan.ownsAttempt(first, generation))
        assertTrue(plan.due(generation).isEmpty())
    }

    @Test fun statusFailureDoesNotPreventTheOtherSimFromBeingRead() {
        val messages = mutableMapOf<Identity, Notice>()
        val retry = readBootPass(pending, messages, { id, _ ->
            if (id == first) error("binder unavailable")
            ReadbackLine.CURRENT
        }) { consume -> consume { id -> assertEquals(second, id); live } }
        assertEquals(setOf(first), retry.keys)
        assertEquals(NoticeKind.READBACK_MISSING, messages[first]?.kind)
        assertEquals(outcome.notice(live), messages[second])
        assertThrows(CancellationException::class.java) {
            readBootPass(retry, messages, { _, _ -> throw CancellationException() }) { fail() }
        }
    }

    @Test fun replacementDuringConnectionSkipsOnlyThatReader() {
        val messages = mutableMapOf<Identity, Notice>()
        var active = lines
        val retry = readBootPass(pending, messages, { id, _ -> id.readbackLine(active, true) }) { consume ->
            active = listOf(first.copy(subId = 99), second)
            consume { id -> assertEquals(second, id); live }
        }
        assertEquals(mapOf(second to outcome.notice(live)), messages)
        assertTrue(retry.isEmpty())
    }

    @Test fun ambiguousIdentitiesAndUnavailableConfigNeverEnterTheReadyBatch() {
        val due = lines.map { it.fileName }.toSet()
        for (other in listOf(first.copy(subId = 99), first.copy(slot = 2))) {
            val active = lines + other
            assertEquals(ReadbackLine.CHANGED, first.readbackLine(active, true))
            val batch = bootBatch(due, active) { true }
            assertEquals(setOf(first.fileName), batch.missing)
            assertEquals(listOf(second), batch.ready)
        }
        val batch = bootBatch(due, lines) { if (it == first) error("no config") else true }
        assertEquals(setOf(first), batch.waiting.keys)
        assertEquals(listOf(second), batch.ready)
    }

    @Test fun closeFailureCannotTriggerASecondWriteOrDiscardCompletedWork() {
        var attempts = 0
        withBootSession<Unit>({ run -> run(Unit); error("close") }) { attempts++ }
        assertEquals(1, attempts)
        assertThrows(IllegalStateException::class.java) {
            withBootSession<Unit>({ error("open") }) { fail() }
        }
        assertThrows(IllegalStateException::class.java) {
            withBootSession<Unit>({ it(Unit) }) { error("mark") }
        }
        assertThrows(CancellationException::class.java) {
            withBootSession<Unit>({ run -> run(Unit); throw CancellationException() }) {}
        }
    }
}
