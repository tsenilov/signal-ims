package win.tshm.signalims.control

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

internal class StartupVoiceTest {
    private val first = Identity(14, 0, 100, true)
    private val second = Identity(22, 1, 200, false)
    private val replacement = second.copy(carrier = 999)
    private val ids = listOf(first, second).associateBy { it.subId }
    private val timing = StartupRead(100L, 160L)
    private val row = LineState(second.slot, true, true, true, profileCode = 3,
        profileSaved = true, autoRestore = true, initialCalls = Settings(false, false),
        wifiVoice = true, checkedAt = 123456L, voiceElapsed = 180L, voiceOrder = 8L,
        confirmedPolicy = 3, settingsAt = 123456L, settingsOrder = 8L)

    @Test fun liveTabWinsOverSavedTabAndDefaultUsesLowestSlot() {
        val active = listOf(second, first)
        assertEquals(first, active.startupLine(first, second.fileName))
        assertEquals(second, active.startupLine(null, second.fileName))
        assertEquals(first, active.startupLine(null, replacement.fileName))
        assertNull(emptyList<Identity>().startupLine(null, second.fileName))
    }

    @Test fun selectedReadPrecedesObserversAndIsReusedForTheFullResult() {
        val calls = mutableListOf<String>()
        val all = ids.readLines(second, observe = { calls += "observe" }, preview = { owner, sample ->
            assertEquals(second, owner)
            assertSame(row, sample)
            calls += "preview"
        }) { id ->
            calls += "read ${id.slot}"
            if (id == second) row else row.copy(slot = first.slot)
        }
        assertEquals(listOf("read 1", "preview", "observe", "read 0"), calls)
        assertEquals(ids.keys, all.keys)
        assertSame(row, all[second.subId])
    }

    @Test fun noPreviewForRegularSessionsOrReplacedPriorityLine() {
        for (priority in listOf(null, replacement)) {
            val calls = mutableListOf<String>()
            ids.readLines(priority, observe = { calls += "observe" }, preview = { _, _ ->
                fail("No preview for this session")
            }) { id -> calls += "read ${id.slot}"; row.copy(slot = id.slot) }
            assertEquals(listOf("observe", "read 0", "read 1"), calls)
        }
    }

    @Test fun interruptionAfterFirstReadDoesNotStartAnotherCommand() {
        val reads = mutableListOf<Identity>()
        assertThrows(CancellationException::class.java) {
            ids.readLines(second, observe = { fail("Unexpected observer") },
                preview = { _, _ -> throw CancellationException() }) { id -> reads += id; row }
        }
        assertEquals(listOf(second), reads)
    }

    @Test fun previewContainsOnlyVoiceAndNeverBecomesAnEditorOrDiagnosis() {
        val early = requireNotNull(row.startupVoice(second, true, null, timing, 230L))
        val state = ControlState(busy = true, knownPair = true, connectPort = 31000, preview = early)
        assertFalse(state.connected)
        assertTrue(state.lines.isEmpty())
        assertNull(state.cachedDiagnosis(second, second, null, 235L))
        assertNull(state.previewFor(replacement))
        assertNull(state.copy(busy = false).previewFor(second))
        assertNull(state.copy(connected = true).previewFor(second))
        assertEquals(LineState(second.slot, null, null, true, wifiVoice = true, checkedAt = 123456L,
            voiceElapsed = 180L, voiceOrder = 8L, voiceOnly = true), state.previewFor(second))
    }

    @Test fun changedSelectionStaleSamplesAndNewerCallbacksSuppressPreview() {
        val event = LiveIms(second, false, null, null, 123457L, 9L, 200L)
        assertNull(row.startupVoice(second, false, null, timing, 230L))
        assertNull(row.startupVoice(first, true, null, timing, 230L))
        assertNull(row.startupVoice(second, true, event, timing, 230L))
        assertNull(row.startupVoice(second, true, null, timing, 181L + FRESH_MS))
        assertNull(row.copy(registered = null).startupVoice(second, true, null, timing, 230L))
        val negative = row.copy(registered = false, wifiVoice = false)
            .startupVoice(second, true, event.copy(identity = first), timing, 230L)
        assertEquals(false, negative?.voice?.registered)
    }

    @Test fun onlyMatchingFrameCanReportDurationsAndNoIdentifiersAreLogged() {
        val early = requireNotNull(row.startupVoice(second, true, null, timing, 230L))
        assertNull(early.displayed(replacement, 8L, 246L))
        assertNull(early.displayed(second, 9L, 246L))
        assertNull(early.displayed(second, 8L, 229L))
        assertEquals("startup discoveryMs=60 readMs=70 displayMs=16 totalMs=146",
            early.displayed(second, 8L, 246L))
    }
}
