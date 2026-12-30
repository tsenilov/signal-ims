package win.tshm.signalims.control

import android.content.Context
import android.os.Looper
import android.provider.Settings.Global
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
internal class BootTraceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val first = Identity(10, 0, 100, false)
    private val second = Identity(11, 1, 200, true)
    private val a = first.fileName
    private val b = second.fileName
    private var elapsed = 73_000L
    private val trace = BootTrace(app) { elapsed }

    @Before fun initBoot() {
        Global.putInt(app.contentResolver, Global.BOOT_COUNT, 7)
    }

    @Test fun firstConfirmationOnEachLineSurvivesLaterSamplesAndProcessRestart() = runBlocking {
        trace.received(7, setOf(a, b))
        val attempt = trace.start(7, 0, setOf(a, b))
        repeat(2) { attempt.searching(a) }
        attempt.settling(a)
        elapsed += 7000
        attempt.checked(a)
        elapsed += 8000
        attempt.checked(b)
        attempt.voiceReady(b)
        elapsed += 2000
        attempt.voiceReady(b)
        attempt.checked(a)
        val fresh = BootTrace(app) { elapsed }
        fresh.reconcile(7, mapOf(a to NoticeKind.RESTORED, b to NoticeKind.RESTORED))
        val firstLine = fresh.events(first).first()
        val secondLine = fresh.events(second).first()
        assertEquals(1, firstLine.count { it.state == BootState.SEARCHING })
        assertTrue(firstLine.any { it.state == BootState.SETTLING })
        assertFalse(firstLine.any { it.state == BootState.VOICE_READY })
        assertEquals(7000L, firstLine.single { it.state == BootState.CHECKED }.delayMs)
        assertEquals(15000L, secondLine.single { it.state == BootState.CHECKED }.delayMs)
        assertEquals(15000L, secondLine.single { it.state == BootState.VOICE_READY }.delayMs)
        assertTrue(listOf(firstLine, secondLine).all { it.last().state == BootState.FINISHED })
    }

    @Test fun workerRestartClosesOnlyTheMarkedAttemptOnceWithoutReplayingWrites() = runBlocking {
        val plan = BootPlan(app)
        plan.set(first, true)
        plan.set(second, true)
        Global.putInt(app.contentResolver, Global.BOOT_COUNT, 8)
        trace.received(8, plan.due(8))
        val attempt = trace.start(8, 0, plan.due(8))
        plan.mark(first, 8)
        attempt.written(a)
        elapsed += 3_000
        repeat(2) { trace.reconcile(8, BootPlan(app).markedResults(8)) }
        val events = trace.events(first).first()
        assertEquals(1, events.count { it.state == BootState.FINISHED })
        assertEquals(BootEvent(1, 3000, BootState.FINISHED, NoticeKind.UNVERIFIED), events.last())
        assertEquals(BootState.STARTED, trace.events(second).first().last().state)
        assertEquals(setOf(b), plan.due(8))
        plan.set(first, true)
        assertTrue(plan.markedResults(8).isEmpty())
    }

    @Test fun restartedProcessKeepsOffsetsAndOnlyTheWaitingSimGetsARetry() = runBlocking {
        trace.received(7, setOf(a, b))
        elapsed += 4_000
        trace.received(7, setOf(a, b))
        elapsed += 1_000
        val attempt = BootTrace(app) { elapsed }.start(7, 0, setOf(a, b))
        attempt.waiting(b, NoticeKind.LOADING)
        elapsed += 2_000
        attempt.waiting(b, NoticeKind.LOADING)
        attempt.waiting(b, NoticeKind.NEED_WIFI)
        attempt.written(a)
        elapsed += 30_000
        attempt.finish(true, mapOf(a to NoticeKind.RESTORED, b to NoticeKind.NEED_WIFI), setOf(b))
        elapsed += 10_000
        trace.start(7, 1, setOf(b)).finish(false, mapOf(b to NoticeKind.SYSTEM_RESTORED), emptySet())

        val shared = listOf(BootEvent(0, 0, BootState.RECEIVED), BootEvent(1, 5000, BootState.STARTED))
        assertEquals(shared + listOf(
            BootEvent(1, 7000, BootState.WRITTEN),
            BootEvent(1, 37000, BootState.FINISHED, NoticeKind.RESTORED),
        ), trace.events(first).first())
        assertEquals(shared + listOf(
            BootEvent(1, 5000, BootState.WAITING, NoticeKind.LOADING),
            BootEvent(1, 7000, BootState.WAITING, NoticeKind.NEED_WIFI),
            BootEvent(1, 37000, BootState.RETRY, NoticeKind.NEED_WIFI),
            BootEvent(2, 47000, BootState.STARTED),
            BootEvent(2, 47000, BootState.FINISHED, NoticeKind.SYSTEM_RESTORED),
        ), trace.events(second).first())
        assertTrue(trace.events(first.copy(subId = 12)).first().isEmpty())
    }

    @Test fun nextBootHidesOldDataAndRejectsLateWorkersEvenWithoutReceiver() = runBlocking {
        trace.received(7, setOf(a, b))
        val old = trace.start(7, 0, setOf(a))
        Global.putInt(app.contentResolver, Global.BOOT_COUNT, 8)
        assertTrue(trace.events(first).first().isEmpty())
        elapsed = 16_000
        trace.start(8, 2, setOf(b)).finish(false, mapOf(b to NoticeKind.NO_ADB), setOf(b))
        old.finish(false, mapOf(a to NoticeKind.CURRENT), emptySet())
        assertTrue(trace.events(first).first().isEmpty())
        assertEquals(listOf(
            BootEvent(3, null, BootState.STARTED),
            BootEvent(3, null, BootState.FINISHED, NoticeKind.NO_ADB),
        ), trace.events(second).first())
    }

    @Test fun alreadyOpenDiagnosticsReceivesEventsFromOtherInstances() = runBlocking {
        val events = withTimeout(5_000) {
            trace.events(first).onEach {
                when (it.size) {
                    0 -> BootTrace(app).received(7, setOf(a))
                    1 -> BootTrace(app).start(7, 0, setOf(a))
                }
                shadowOf(Looper.getMainLooper()).idle()
            }.take(3).toList()
        }
        assertEquals(listOf(null, BootState.RECEIVED, BootState.STARTED), events.map { it.lastOrNull()?.state })
    }

    @Test fun boundedHistoryRejectsUnrecognizedKeysAndFreeText() = runBlocking {
        trace.received(7, setOf(a, "private text"))
        val attempt = trace.start(7, 0, setOf(a))
        repeat(64) {
            attempt.waiting(a, if (it % 2 == 0) NoticeKind.IN_CALL else NoticeKind.NEED_WIFI)
        }
        attempt.finish(false, mapOf(a to NoticeKind.NO_PERMISSION), emptySet())
        val events = trace.events(first).first()
        assertEquals(48, events.size)
        assertEquals(BootEvent(1, 0, BootState.FINISHED, NoticeKind.NO_PERMISSION), events.last())
        val stored = app.getSharedPreferences("boot_trace_v1", Context.MODE_PRIVATE)
        assertEquals(setOf("boot", "origin", a), stored.all.keys)
        for (invalid in listOf("0|5|STARTED|", "1|-3|WRITTEN|", "1|2|WAITING|", "1|2|RETRY|private text",
            "1|1|FINISHED|RESTORED|extra", "1|5|unexpected|", "0|1|RECEIVED|")) {
            assertNull(BootEvent.decode(invalid))
        }
    }

    @Test fun telemetryFailuresAreIsolatedAndCancellationPropagates() {
        val failed = BootTrace(app) { error("clock unavailable") }
        failed.received(7, setOf(a))
        failed.start(7, 0, setOf(a)).written(a)
        assertThrows(CancellationException::class.java) {
            BootTrace(app) { throw CancellationException() }.received(7, setOf(a))
        }
    }
}
