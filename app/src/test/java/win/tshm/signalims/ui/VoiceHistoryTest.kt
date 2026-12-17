package win.tshm.signalims.ui

import android.net.wifi.WifiManager
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.ui.WifiPhase.*

internal class VoiceHistoryTest {
    @Test fun wifiPowerTransitionsLockBeforeDefaultNetworkChanges() {
        assertTrue(wifiBlocked(WifiManager.WIFI_STATE_DISABLING, false))
        assertTrue(wifiBlocked(WifiManager.WIFI_STATE_DISABLED, false))
        assertTrue(wifiBlocked(WifiManager.WIFI_STATE_ENABLING, false))
        assertTrue(wifiBlocked(WifiManager.WIFI_STATE_UNKNOWN, true))
        assertFalse(wifiBlocked(WifiManager.WIFI_STATE_ENABLED, true))
    }

    @Test fun roundTripUsesElapsedTimeAndWaitsForVoice() {
        val t = RouteTracker()
        assertNull(t.observe(ONLINE, 2, false, 40, 1000))
        assertNull(t.observe(OFFLINE, 0, true, 100, 1100))
        assertNull(t.observe(OFFLINE, 0, false, 900, 2000))
        assertEquals(Transition(Route.VoWiFi, Route.VoLTE, 900, 1200),
            t.observe(OFFLINE, 1, false, 1300, 900))
        assertNull(t.observe(CHECKING, 0, false, 1400, 950))
        assertNull(t.observe(ONLINE, 1, false, 2100, 2000))
        assertEquals(Transition(Route.VoLTE, Route.VoWiFi, 3000, 1200),
            t.observe(ONLINE, 2, false, 2600, 3000))
        assertNull(t.observe(ONLINE, 2, false, 2700, 3100))
    }

    @Test fun unknownStartsAndAmbiguousCapabilitiesNeverInventADuration() {
        val t = RouteTracker()
        assertNull(t.observe(ONLINE, 3, false, 1, 1))
        assertNull(t.observe(ONLINE, 1, false, 2, 2))
        assertNull(t.observe(ONLINE, 4, false, 300, 300)!!.duration)
        assertNull(t.observe(ONLINE, 0, true, 400, 400))
        assertNull(t.observe(ONLINE, 2, false, 92000, 92000)!!.duration)
        assertNull(RouteTracker().observe(OFFLINE, 1, false, 93000, 93000))
    }

    @Test fun registrationMayStartWellBeforeWifiDisconnect() {
        val t = RouteTracker()
        t.observe(ONLINE, 2, false, 1, 1)
        t.observe(ONLINE, 0, true, 100, 100)
        t.observe(OFFLINE, 0, true, 5100, 5100)
        assertEquals(6200L, t.observe(OFFLINE, 1, false, 6300, 6300)!!.duration)
    }

    @Test fun newestTenOnlyAndMalformedRowsIgnored() {
        var entries = emptyList<Transition>()
        for (i in 1L..13L) entries = entries.prepend(Transition(Route.VoLTE, Route.VoNR, i, null))
        assertEquals((13L downTo 4L).toList(), entries.map { it.at })
        assertEquals(entries, entries.map { Transition.decode(it.encode()) })
        assertNull(Transition.decode("VoLTE,VoLTE,1,345"))
        assertNull(Transition.decode("VoLTE,VoNR,1,99000"))
        assertNull(Transition.decode("broken"))
    }

    @Test fun rapidWifiBounceCancelsTheAbandonedTimer() {
        val t = RouteTracker()
        t.observe(ONLINE, 2, false, 1, 1)
        t.observe(OFFLINE, 0, true, 100, 100)
        t.observe(CHECKING, 0, false, 200, 200)
        assertNull(t.observe(ONLINE, 2, false, 300, 300))
        t.observe(OFFLINE, 0, false, 400, 400)
        assertEquals(500L, t.observe(OFFLINE, 1, false, 900, 900)!!.duration)
    }

    @Test fun missingDurationsExcludedAndDirectionsNotPooled() {
        val entries = listOf(Transition(Route.VoLTE, Route.VoWiFi, 1, 22000L),
            Transition(Route.VoLTE, Route.VoWiFi, 2, 24000L),
            Transition(Route.VoLTE, Route.VoWiFi, 3, null),
            Transition(Route.VoWiFi, Route.VoLTE, 4, 2100L),
            Transition(Route.VoLTE, Route.VoNR, 5, null))
        assertEquals(mapOf((Route.VoLTE to Route.VoWiFi) to 23000L,
            (Route.VoWiFi to Route.VoLTE) to 2100L), entries.averages())
    }

    @Test fun sourceTimesAreIndependentOfRenderAndWallClock() {
        val id = win.tshm.signalims.control.Identity(1, 1, 100, true)
        val log = mutableListOf<Transition>()
        val s = RouteSession(id, ONLINE, 10L) { log.add(it) }
        s.sample(id, 1, 12, 10000, 2, false)
        s.network(OFFLINE, 15)
        s.sample(id.copy(slot = 0), 2, 18, 11000, 1, false)
        s.sample(id, 3, 2115, 8000, 1, false)
        s.sample(id, 2, 2000, 8200, 4, false)
        assertEquals(listOf(Transition(Route.VoWiFi, Route.VoLTE, 8000, 2100)), log)
    }

    @Test fun returningFromBackgroundCannotReplayAnOldSnapshot() {
        val id = win.tshm.signalims.control.Identity(1, 1, 100, true)
        val s = RouteSession(id, OFFLINE, 3000L) { fail("unexpected transition") }
        s.sample(id, 4, 2999, 42, 4, false)
        s.sample(id, 5, 3050, 50, 2, false)
        s.sample(id, 6, 3100, 53, 1, false)
    }
}
