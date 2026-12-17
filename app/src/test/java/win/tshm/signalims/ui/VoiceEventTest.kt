package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class VoiceEventTest {
    private val id = Identity(12, 1, 100, true)
    private val line = LineState(1, true, true, true, lteVoice = true, checkedAt = 1000L)
    private val event = LiveIms(id, true, Bearer.WIFI, true, 46000L)
    private val wifi = OfflineReading(id, event.snapshot(0), event.observedAt)

    @Test fun lateWifiUpdatesVoiceWithoutChangingSettings() {
        val result = line.withEvent(id, event, wifi)
        assertEquals(2, result.activeVoiceMask(false))
        assertEquals(line.editBasis(), result.editBasis())
        assertEquals(46000L, result.checkedAt)
    }

    @Test fun lostRegistrationImmediatelyHidesPreviousRoute() {
        val active = line.withEvent(id, event, wifi)
        for (state in listOf(null, false)) {
            val lost = event.copy(registered = state, bearer = null, voice = null, observedAt = 47000L)
            assertEquals(0, active.withEvent(id, lost, null).activeVoiceMask(false))
            assertEquals(0, active.withEvent(id, lost, wifi).activeVoiceMask(false))
            val fresh = OfflineReading(id, lost.snapshot(0), lost.observedAt)
            assertEquals(state, active.withEvent(id, lost, fresh).registered)
        }
    }

    @Test fun rejectAnotherSimAndOlderEvents() {
        assertSame(line, line.withEvent(id.copy(carrier = 123), event, wifi))
        assertSame(line, line.withEvent(id, event.copy(observedAt = 100), wifi))
        assertEquals(0, line.withEvent(id, event, wifi.copy(id = id.copy(slot = 0))).activeVoiceMask(false))
    }
}
