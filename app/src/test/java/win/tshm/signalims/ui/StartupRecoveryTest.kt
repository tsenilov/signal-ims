package win.tshm.signalims.ui

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class StartupRecoveryTest {
    private val id = Identity(12, 1, 200, true)
    private val first = LineState(1, true, true, false, checkedAt = 100L, voiceOrder = 1L, voiceElapsed = 100L)
    private val event = LiveIms(id, null, null, false, 101L, 2L, 100L)
    private val guarded = first.guardVoice(id, null, event)
    private val busy = ControlState(connected = true, busy = true, lines = mapOf(id.subId to guarded))

    @Test fun incompleteCapabilityKeepsNegativeAndRechecksOnlyAfterRelease() = runBlocking {
        assertSame(first, guarded)
        assertSame(first, first.withEvent(id, event, null))
        val states = MutableStateFlow(busy)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { states.awaitVoiceConfirmation(event) }
        assertFalse(pending.isCompleted)
        states.value = busy.copy(busy = false, watching = id.subId)
        yield()
        assertFalse(pending.isCompleted)
        states.value = busy.copy(busy = false)
        assertTrue(pending.await())
        assertTrue(event.canConfirm(first, 6200L, null))
        assertTrue(shouldReadVoice(guarded, guarded, id, event, event, false))
        val fresh = first.copy(voiceOrder = 3L, voiceElapsed = 6300L, checkedAt = 6300L)
        assertSame(fresh, fresh.withEvent(id, event, null))
        assertEquals(false, fresh.registered)
        assertFalse(event.canConfirm(fresh, 6500L, null))
        assertFalse(event.copy(order = 4L, elapsed = 6400L).canConfirm(fresh, 6500L, 6200L))
        assertFalse(event.canConfirm(guarded, 12500L, null))
    }

    @Test fun selectionCancellationAndNewerCallbackPreventFallback() = runBlocking {
        val states = MutableStateFlow(busy)
        var calls = 0
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            if (states.awaitVoiceConfirmation(event)) calls++
        }
        pending.cancelAndJoin()
        states.value = busy.copy(busy = false)
        assertEquals(0, calls)
        val changed = event.copy(registered = false, order = 3L)
        assertFalse(shouldReadVoice(guarded, guarded, id, changed, event, false))
        assertFalse(shouldReadVoice(guarded, guarded, id.copy(carrier = 123), event, event, false))
        assertFalse(shouldReadVoice(guarded, guarded, id, event, event, true))
        val reading = OfflineReading(id, changed.snapshot(0), changed.observedAt, changed.order)
        assertEquals(false, guarded.withEvent(id, changed, reading).registered)
    }

    @Test fun cancelledOrDiscardedReadAllowsReplacementButPublicationThrottles() = runBlocking {
        val attempts = VoiceFallbacks()
        val next = event.copy(elapsed = 301L, order = 3L)
        var calls = 0
        val tab = launch(start = CoroutineStart.UNDISPATCHED) {
            attempts.attempt(event, guarded, 300L) { calls++; throw CancellationException() }
        }
        tab.join()
        assertTrue(tab.isCancelled)
        attempts.attempt(event, guarded, 501L) { calls++; false }
        attempts.attempt(next, guarded, 702L) { calls++; true }
        attempts.attempt(next, guarded, 903L) { fail("Published result must throttle"); true }
        assertEquals(3, calls)
    }

    @Test fun failedReadThrottlesOnlyItsLine() = runBlocking {
        val attempts = VoiceFallbacks()
        var calls = 0
        try {
            attempts.attempt(event, guarded, 300L) { calls++; throw java.io.IOException() }
            fail("Expected device error")
        } catch (_: java.io.IOException) { }
        attempts.attempt(event, guarded, 501L) { fail("Failure must throttle"); true }
        attempts.attempt(event.copy(identity = id.copy(carrier = 123)), guarded, 501L) { calls++; true }
        attempts.attempt(event.copy(elapsed = 30_000L), guarded, 30_300L) { calls++; true }
        assertEquals(3, calls)
    }

    @Test fun callbackBeforePreviewStillMeasuresTheFirstResolvedAndStableFrame() {
        val timing = StartupRead(10L, 40L)
        val preview = first.startupVoice(id, true, event.copy(registering = true), timing, 120L)
        assertNull(preview)
        val frames = StartupFrames(id, timing, preview)
        assertNull(frames.frame(0L, 125L))
        assertEquals("startup firstVisibleMs=200", frames.frame(3L, 210L))
        assertEquals("startup stableMs=240 dwellMs=1500 resets=0", frames.stable(250L))
    }

    @Test fun capability210msAfterFirstFrameKeepsTheOriginalTimeAndNoLossAcrossPublication() {
        val timing = StartupRead(10L, 40L)
        val preview = requireNotNull(first.startupVoice(id, true, null, timing, 120L))
        val frames = StartupFrames(id, timing, preview)
        assertNotNull(frames.frame(first.voiceOrder, 130L))
        val capability = event.copy(observedAt = 340L, elapsed = 340L)
        val published = first.guardVoice(id, null, capability)
        for (row in listOf(preview.voice, published)) {
            val display = row.withEvent(id, capability, null).forDisplay(340L)
            assertEquals(false, display.registered)
            assertEquals(first.checkedAt, display.checkedAt)
            assertEquals(first.voiceOrder, display.voiceOrder)
            val loss = display.frameLoss(checking = false, resolving = true)
            assertNull(loss)
            assertNull(frames.frame(if (loss == null) display.voiceOrder else 0L, 340L, loss))
        }
        assertNotNull(first.startupVoice(id, true, capability, timing, 350L))
        assertEquals("startup stableMs=340 dwellMs=1500 resets=0", frames.stable(350L))
    }

    @Test fun onlyFreshNegativeSurvivesAndAnyActualTransitionHidesItImmediately() {
        val positive = first.copy(registered = true, wifiVoice = true)
        assertNull(positive.guardVoice(id, null, event).registered)
        assertNull(positive.withEvent(id, event, null).wifiVoice)
        assertFalse(first.keepsNegative(id.copy(carrier = 123), event))
        assertFalse(first.copy(previousOnly = true).keepsNegative(id, event))
        assertFalse(first.keepsNegative(id, event.copy(elapsed = 101L + FRESH_MS)))
        for (change in listOf(event.copy(registering = true), event.copy(voice = null),
                event.copy(registered = true, bearer = Bearer.WIFI))) {
            assertNull(first.guardVoice(id, null, change).registered)
            assertNull(first.withEvent(id, change, null).registered)
        }
        val duplicate = event.copy(registered = false)
        assertSame(first, first.withEvent(id, duplicate, null))
        val verified = OfflineReading(id, duplicate.snapshot(0), duplicate.observedAt, duplicate.order)
        assertEquals(duplicate.observedAt, first.withEvent(id, duplicate, verified).checkedAt)
    }

    @Test fun repeatedUnresolvedFramesCountOncePerLoss() {
        val preview = requireNotNull(first.startupVoice(id, true, null, StartupRead(10L, 40L), 120L))
        val frames = StartupFrames(id, StartupRead(10L, 40L), preview)
        assertNull(frames.frame(0L, 120L))
        assertEquals(preview.displayed(id, 1L, 130L), frames.frame(1L, 130L))
        assertEquals("startup lossMs=130 resets=1 reason=HANDOVER", frames.frame(0L, 140L, FrameLoss.HANDOVER))
        assertNull(frames.frame(0L, 150L))
        assertNull(frames.frame(3L, 220L))
        assertEquals("startup stableMs=210 dwellMs=1500 resets=1", frames.stable(220L))
    }

    @Test fun selectedTitleSurvivesPublicationAndCapabilityWithoutWaitingForIdle() {
        val timing = StartupRead(10L, 40L)
        val preview = requireNotNull(first.startupVoice(id, true, null, timing, 120L))
        val title = HeaderTitle(id, false, 0, null)
        val early = HeaderFrame(title, preview.voice)
        val published = HeaderFrame(title, busy.lines.getValue(id.subId))
        assertTrue(early.current(event))
        assertTrue(published.current(event))
        assertEquals(early.title, published.title)
        assertFalse(early.current(event.copy(registering = true)))
        assertFalse(published.current(event.copy(registered = true)))
        assertFalse(early.copy(title = title.copy(loss = FrameLoss.HANDOVER)).current(null))
        assertFalse(early.copy(line = first.copy(previousOnly = true)).current(null))
        assertEquals("startup allLinesMs=2040 lines=2", timing.linesReady(2050L, 2))
        val frames = StartupFrames(id, timing, preview)
        assertEquals("startup interruptedMs=390 waitedMs=270 reason=CANCELLED",
            frames.interrupted(130L, 400L, "CANCELLED"))
    }

    @Test fun reuseOnlyTheSameVerifiedCallbackAcrossConnectionPublication() {
        val signal = event.copy(registered = false)
        val sample = OfflineReading(id, signal.snapshot(0), signal.observedAt, signal.order)
        assertTrue(sample.matchesCallback(signal))
        assertFalse(sample.matchesCallback(event))
        assertFalse(sample.matchesCallback(signal.copy(identity = id.copy(carrier = 123))))
        assertFalse(sample.matchesCallback(signal.copy(order = 3L)))
        assertFalse(sample.matchesCallback(signal.copy(observedAt = 102L)))
        assertFalse(sample.matchesCallback(signal.copy(registered = true)))
    }
}
