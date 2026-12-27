package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class TwoLineHistoryTest {
    private val first = Identity(8, 0, 100, false)
    private val second = Identity(9, 1, 200, true)

    @Test fun changingTabsDoesNotMergeLinesOrResetTheSecondTimer() {
        val history = listOf(first, second).associateWith { mutableListOf<Transition>() }
        val sessions = history.mapValues { (id, log) -> RouteSession(id, WifiPhase.OFFLINE, 100, log::add) }
        val other = sessions.getValue(second)
        other.sample(second, 1, 150, 150, 1, false)
        sessions.values.forEach { it.network(WifiPhase.CHECKING, 200) }
        other.sample(first, 9, 400, 400, 2, false)
        other.sample(second, 2, 500, 500, 2, false)
        sessions.values.forEach { it.network(WifiPhase.OFFLINE, 600) }
        other.sample(second, 3, 900, 900, 1, false)
        assertTrue(history.getValue(first).isEmpty())
        assertEquals(listOf(Route.VoWiFi, Route.VoLTE), history.getValue(second).map { it.to })
        assertEquals(listOf(300L, 300L), history.getValue(second).map { it.duration })
    }

    @Test fun negativeVoiceStopsOnlyForTheValidatedEvent() {
        val event = LiveIms(first, true, Bearer.CELL, false, 500, 42, 320)
        val sample = OfflineReading(first, event.snapshot(13), 500, 42, 320)
        assertTrue(event.settledWithoutVoice(sample))
        assertTrue(event.copy(registered = false, voice = null).settledWithoutVoice(sample.copy(snapshot = Snapshot(null, null, false))))
        assertFalse(event.settledWithoutVoice(sample.copy(id = second)))
        assertFalse(event.settledWithoutVoice(sample.copy(order = 41)))
        assertFalse(event.copy(voice = true).settledWithoutVoice(sample))
        assertFalse(event.copy(voice = null).settledWithoutVoice(sample))
    }

    @Test fun cachedStatusNeverUnlocksEditingOrClaimsCurrentService() {
        val saved = PastVoice(1000L, 2)
        val line = saved.display(1, 1200L)
        assertTrue(line.previousOnly)
        assertNull(line.volte)
        assertNull(line.vowifi)
        assertEquals(0, line.activeVoiceMask(false))
        assertTrue(line.wifiVoice == true)
        assertNull(saved.display(1, 999L).registered)
        assertNull(saved.display(1, 1000L + CACHE_MS).registered)
        assertNull(PastVoice(1000L, 8).display(1, 1200L).registered)
    }
}
