package win.tshm.signalims.control

import android.telephony.TelephonyManager
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.ui.*

internal class LiveImsTest {
    private val id = Identity(11, 1, 100, true)
    private val live = LiveIms(id, true, Bearer.CELL, true, 1500L, 1L)

    @Test fun retryTransientSubscriptionGapOnlyForCurrentEvent() = kotlinx.coroutines.runBlocking {
        var attempts = 0
        val pauses = mutableListOf<Long>()
        val wifi = live.copy(bearer = Bearer.WIFI)
        val reading = OfflineReading(id, wifi.snapshot(0), wifi.observedAt, wifi.order)
        assertEquals(reading, readCurrentEvent(wifi, { wifi }, { pauses.add(it) }) {
            if (++attempts < 3) null else reading
        })
        assertEquals(listOf(400L, 1400L), pauses)
        assertEquals(2, reading.snapshot.confirmedVoice)
    }

    @Test fun skipReplacedEventAndBoundRetries() = kotlinx.coroutines.runBlocking {
        var attempts = 0
        assertNull(readCurrentEvent(live, { live }, {}) { attempts++; null })
        assertEquals(3, attempts)
        var current = live
        assertNull(readCurrentEvent(live, { current }, { current = live.copy(order = 2L) }) {
            attempts++
            null
        })
        assertEquals(4, attempts)
        assertNull(readCurrentEvent(live, { live }, {}) {
            OfflineReading(id.copy(slot = 0), live.snapshot(0), 0, live.order)
        })
    }

    @Test fun partialBootReadUsesLatestVoiceAndPreviouslyConfirmedSwitches() {
        val ok = Notice(NoticeKind.RESTORED, live = Snapshot.parse("SIGNAL1 11100"))
        val partial = Notice(NoticeKind.READBACK_MISSING, live = Snapshot.parse("SIGNAL1 1?101"))
        val merged = ok.afterRead(partial)
        assertEquals(NoticeKind.RESTORED, merged.kind)
        assertEquals(Snapshot.parse("SIGNAL1 11101"), merged.live)
    }

    @Test fun missingBootRetryKeepsSwitchProofButDropsVoice() {
        val ok = Notice(NoticeKind.RESTORED, live = Snapshot(true, true, true, wifiVoice = true))
        val next = ok.afterRead(Notice(NoticeKind.READBACK_MISSING))
        assertEquals(NoticeKind.RESTORED, next.kind)
        assertEquals(Settings(true, true), next.live?.settings)
        assertNull(next.live?.registered)
        assertEquals(NoticeKind.MISMATCH, next.afterRead(Notice(NoticeKind.MISMATCH)).kind)
    }

    @Test fun cellularNetworkTypeIsNotEvidenceOfImsOrVoice() {
        for (radio in listOf(TelephonyManager.NETWORK_TYPE_LTE, TelephonyManager.NETWORK_TYPE_NR)) {
            assertEquals(0, live.copy(registered = false).snapshot(radio).confirmedVoice)
            assertEquals(0, live.copy(voice = null).snapshot(radio).confirmedVoice)
            assertEquals(0, live.copy(voice = false).snapshot(radio).confirmedVoice)
            assertEquals(0, live.copy(bearer = Bearer.OTHER).snapshot(radio).confirmedVoice)
        }
        assertEquals(0, live.snapshot(TelephonyManager.NETWORK_TYPE_UNKNOWN).confirmedVoice)
        assertEquals(1, live.snapshot(TelephonyManager.NETWORK_TYPE_LTE).confirmedVoice)
        assertEquals(4, live.snapshot(TelephonyManager.NETWORK_TYPE_NR).confirmedVoice)
    }

    @Test fun rejectOldWifiAndAnotherSubscription() {
        assertTrue(live.accepted(id, null))
        assertFalse(live.accepted(id.copy(subId = 12), null))
        assertFalse(live.accepted(id.copy(slot = 0), null))
        assertFalse(live.copy(bearer = Bearer.WIFI).accepted(id, null))
    }

    @Test fun cellularEventSurvivesDelayedNetworkCallbackUnlessContradicted() {
        val later = LineState(1, true, true, true, lteVoice = true, checkedAt = 9000L, voiceOrder = 2L)
        assertTrue(live.accepted(id, later))
        assertFalse(live.accepted(id, later.copy(wifiVoice = true)))
        assertFalse(live.accepted(id, later.copy(registered = false)))
        assertFalse(live.accepted(id, later.copy(slot = 0)))
        assertTrue(live.copy(order = 3L).accepted(id, later.copy(wifiVoice = true)))
    }

    @Test fun stopSamplingOnlyAfterCurrentWifiVoiceConfirmation() {
        val wifi = live.copy(bearer = Bearer.WIFI)
        val line = LineState(1, true, true, true, lteVoice = true)
        assertFalse(line.wifiConfirmed(id, wifi))
        assertTrue(line.wifiConfirmed(id, wifi, wifi.order))
        assertFalse(line.wifiConfirmed(id, wifi, wifi.order + 1))
        assertFalse(line.wifiConfirmed(id, wifi.copy(voice = null)))
        assertFalse(line.wifiConfirmed(id, wifi.copy(registered = false)))
        assertFalse(line.wifiConfirmed(id.copy(subId = 12), wifi))
        assertFalse(line.copy(voiceOrder = 2).wifiConfirmed(id, wifi))
        assertFalse(line.copy(wifiVoice = true).wifiConfirmed(id, live))
    }

    @Test fun unavailableSimDuringHandoverIsNotARegistrationResult() {
        assertFalse(id.stillActive { throw ControlError("SIM list not available") })
        assertFalse(id.stillActive { throw SecurityException() })
        assertFalse(id.stillActive { listOf(id.copy(carrier = 200)) })
        assertTrue(id.stillActive { listOf(id) })
    }

    @Test fun offlineIsReadOnlyEvenWithConfirmedVoice() {
        val line = LineState(1, true, true, true, wifiVoice = true, profileBase = "a".repeat(64))
        assertTrue(line.editableProfile())
        val offline = line.offline(OfflineReading(id, live.snapshot(TelephonyManager.NETWORK_TYPE_LTE), 1500))
        assertFalse(offline.editableProfile())
        assertFalse(offline.quickApply(quickMask))
        assertEquals(1, offline.activeVoiceMask(false))
        assertEquals(0, offline.activeVoiceMask(true))
        assertEquals(0, offline.offline(null).activeVoiceMask(false))
        assertNull(offline.offline(null).registered)
    }

    @Test fun requestIsSingleUseAndNeverEncodesASimOrAWrite() {
        var consumed = ""
        ImsEvents.start()
        try {
            EventRequests.submit(listOf(id)) { key ->
                assertNull(EventRequests.take("invalid"))
                assertTrue(EventRequests.take(key)!!.register { it == id })
                assertNull(EventRequests.take(key))
                assertTrue(eventCommand(key).contains("--no-restart -e observe "))
                assertFalse(eventCommand(key).contains("request"))
                consumed = key
            }
        } finally { ImsEvents.stop() }
        assertNull(EventRequests.take(consumed))
        EventRequests.submit(listOf(id)) { key -> consumed = key }
        assertNull(EventRequests.take(consumed))
        assertThrows(IllegalArgumentException::class.java) { eventCommand("garbage") }
    }

    @Test fun oneObserverCommandHandlesEachSimIndependentlyAndExpiresOnReturn() {
        val second = id.copy(subId = 55, slot = 0)
        val seen = mutableListOf<Identity>()
        ImsEvents.start()
        try {
            val late = EventRequests.submit(listOf(id, second, id)) { key ->
                val ticket = requireNotNull(EventRequests.take(key))
                assertTrue(ticket.register { line ->
                    seen += line
                    if (line == id) throw SecurityException()
                    true
                })
                assertNull(EventRequests.take(key))
                ticket
            }
            assertFalse(late.register { fail("released ticket"); true })
            assertEquals(listOf(id, second), seen)
            EventRequests.submit(listOf(id, second)) { key ->
                val ticket = requireNotNull(EventRequests.take(key))
                ImsEvents.stop()
                ImsEvents.start()
                assertFalse(ticket.register { seen += it; true })
            }
            assertEquals(listOf(id, second), seen)
        } finally { ImsEvents.stop() }
    }

    @Test fun oneReadSatisfiesConcurrentForegroundRequests() {
        val old = LineState(1, true, true, true, voiceOrder = 2L)
        val trigger = live.copy(bearer = Bearer.WIFI, voice = null, order = 3L)
        val fresh = old.copy(voiceOrder = 4L, wifiVoice = true)
        assertTrue(shouldReadVoice(old, old, id, trigger, trigger, false))
        assertFalse(shouldReadVoice(fresh, old, id, trigger, null, false))
        assertFalse(shouldReadVoice(fresh, old, id, trigger, trigger, false))
        assertFalse(shouldReadVoice(old, old, id, live, trigger, false))
        assertFalse(shouldReadVoice(old, old, id, trigger, trigger, true))
    }

    @Test fun fallbackThrottlesOnlyWhenCellVoiceIsConfirmed() {
        val active = LineState(1, true, true, true, lteVoice = true, voiceOrder = 2L)
        assertTrue(live.hasVoiceFor(id, active))
        assertFalse(live.copy(voice = null).hasVoiceFor(id, active))
        assertFalse(live.copy(bearer = Bearer.WIFI).hasVoiceFor(id, active))
        assertFalse(live.hasVoiceFor(id.copy(subId = 5), active))
        assertFalse(live.hasVoiceFor(id, active.copy(registered = false)))
    }
}
