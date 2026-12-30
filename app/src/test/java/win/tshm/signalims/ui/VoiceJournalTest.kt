package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import win.tshm.signalims.control.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class VoiceJournalTest {
    @Test fun sameCallbackCanResolveAfterJournalRecreationAndUndo() {
        val app = RuntimeEnvironment.getApplication()
        val at = System.currentTimeMillis() - 3_000L
        val ids = listOf(Identity(10, 0, 100, false), Identity(11, 1, 200, true))
        val events = ids.mapIndexed { i, id -> LiveIms(id, true, Bearer.CELL, true, at, 23L + i) }
        for (event in events) {
            VoiceJournal(app, event.identity).rememberStatus(at, event.snapshot(0), event.order)
        }
        for ((i, event) in events.withIndex()) {
            val journal = VoiceJournal(app, event.identity)
            journal.rememberStatus(at, event.snapshot(13), events[1 - i].order)
            assertEquals(PastVoice(at, 0), journal.lastStatus)
            if (i == 1) {
                journal.clear()
                journal.clear()
                VoiceJournal(app, event.identity).rememberStatus(at, event.snapshot(13), event.order)
                assertNull(VoiceJournal(app, event.identity).lastStatus)
                journal.undo(emptyList())
            }
            VoiceJournal(app, event.identity).rememberStatus(at, event.snapshot(if (i == 0) 13 else 20), event.order)
            val stored = VoiceJournal(app, event.identity)
            assertEquals(PastVoice(at, if (i == 0) 1 else 4), stored.lastStatus)
            assertEquals(if (i == 0) at else 0L, stored.lastLteSuccess)
        }
    }

    @Test fun savedTimestampAloneCannotEstablishCallbackOwnership() {
        val app = RuntimeEnvironment.getApplication()
        val id = Identity(12, 0, 101, true)
        val at = System.currentTimeMillis() - 3_000L
        val event = LiveIms(id, true, Bearer.CELL, true, at, 23L)
        app.getSharedPreferences("voice_history_v1", 0).edit()
            .putString("voice_" + id.fileName, "$at,0").apply()
        val journal = VoiceJournal(app, id)
        journal.rememberStatus(at, event.snapshot(13), event.order)
        journal.rememberStatus(at, event.snapshot(13))
        assertEquals(PastVoice(at, 0), journal.lastStatus)
        assertEquals(0L, journal.lastLteSuccess)
    }
}
