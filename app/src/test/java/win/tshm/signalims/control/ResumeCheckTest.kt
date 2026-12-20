package win.tshm.signalims.control

import android.telephony.TelephonyManager
import org.junit.Assert.*
import org.junit.Test

class ResumeCheckTest {
    private val first = Identity(7, 0, 100, false)
    private val second = Identity(8, 1, 200, true)
    private val active = listOf(first, second)
    private val known = active.associateBy { it.subId }
    private val rejected = LineState(0, true, true, false, availableVoice = 3, confirmedPolicy = 3,
        checkedAt = 1_000L, voiceElapsed = 900L, voiceOrder = 8, findings = NetworkFindings(true))
    private val accepted = rejected.copy(slot = 1, registered = true, wifiVoice = true,
        findings = NetworkFindings(), voiceOrder = 9)
    private val lines = mapOf(7 to rejected, 8 to accepted)
    private val wifi = LiveIms(second, true, Bearer.WIFI, true, 2500L, 10)

    @Test fun requiresTheWholeSameSetOfSubscriptions() {
        assertTrue(mayResume(30_000L, 121_000L, known, active.reversed(), lines))
        for (ids in listOf(emptyList(), listOf(first), listOf(first, first),
            listOf(first, second.copy(embedded = false)), listOf(first, second.copy(carrier = 42)),
            listOf(first, second.copy(subId = 9)), listOf(first, second.copy(slot = 0))))
            assertFalse(mayResume(1L, 2000L, known, ids, lines))
        assertFalse(mayResume(1L, 2000L, known, active, lines - 8))
    }

    @Test fun bothReadingsMustBeFreshAndComplete() {
        assertFalse(mayResume(-1L, 2000L, known, active, lines))
        assertFalse(mayResume(30_001L, 2000L, known, active, lines))
        assertTrue(mayResume(0L, 121_001L, known, active, lines))
        assertTrue(mayResume(0L, 600_999L, known, active, lines))
        assertFalse(mayResume(0L, 601_000L, known, active, lines))
        assertFalse(mayResume(0L, 999L, known, active, lines))
        for (bad in listOf(accepted.copy(registered = null), accepted.copy(volte = null),
            accepted.copy(confirmedPolicy = null), accepted.copy(confirmedPolicy = 1),
            accepted.copy(profilePending = true), accepted.copy(blocked = NO_WIFI),
            accepted.copy(conflict = true), accepted.copy(pending = true)))
            assertFalse(mayResume(1L, 2000L, known, active, lines + (8 to bad)))
    }

    @Test fun onlyMatchingRegistrationAndTransportCanConfirmASample() {
        val confirmed = requireNotNull(accepted.confirmResume(second, wifi, 0, 3))
        assertEquals(accepted.copy(voiceOrder = 10L), confirmed)
        assertNull(accepted.confirmResume(second, wifi, 0, null))
        assertNull(accepted.confirmResume(second, wifi, 0, 1))
        assertNull(accepted.confirmResume(second, wifi.copy(identity = first), 0, 3))
        assertNull(accepted.confirmResume(second, wifi.copy(registered = false), 0, 3))
        assertNull(accepted.confirmResume(second, wifi.copy(voice = null), 0, 3))
        val mobile = wifi.copy(bearer = Bearer.CELL)
        val lte = accepted.copy(lteVoice = true, wifiVoice = false)
        assertNull(lte.confirmResume(second, mobile, 0, 3))
        assertNull(lte.confirmResume(second, mobile, TelephonyManager.NETWORK_TYPE_NR, 3))
        assertNotNull(lte.confirmResume(second, mobile, TelephonyManager.NETWORK_TYPE_LTE, 3))
        val refusal = LiveIms(first, false, null, null, 2000L, 11)
        assertEquals(rejected.copy(voiceOrder = 11L), rejected.confirmResume(first, refusal, 0, 3))
    }

    @Test fun onlyVerifiedEventsAndIdenticalHiddenRepeatsCanBeReused() {
        assertFalse(wifi.usableAfter(11, 9))
        assertTrue(wifi.usableAfter(11, 11))
        assertFalse(wifi.usableAfter(12, 11))
        assertTrue(wifi.sameRegistration(true, Bearer.WIFI))
        assertFalse(wifi.sameRegistration(true, Bearer.CELL))
        assertFalse(wifi.sameRegistration(null, null))
        assertFalse(wifi.sameRegistration(false, null))
        assertFalse(wifi.sameCapabilities(true, false, false))
        val full = wifi.copy(video = false, sms = true)
        assertTrue(full.sameCapabilities(true, false, true))
        assertFalse(full.sameCapabilities(true, false, false))
        assertFalse(full.sameCapabilities(false, false, true))
        assertFalse(full.sameCapabilities(true, true, true))
    }

    @Test fun aBrokenIntervalInvalidatesOnlyTheAffectedEvent() {
        assertTrue(uninterrupted(9, 10, 10, false))
        assertFalse(uninterrupted(9, 10, 10, true))
        assertFalse(uninterrupted(9, 10, 8, false))
        assertFalse(uninterrupted(9, 10, 0, false))
        assertTrue(uninterrupted(11, 10, 0, true))
    }

    @Test fun aMissingCallbackDoesNotInvalidateTheOtherSimOrMoveTheTimestamp() {
        val missing = requireNotNull(rejected.resumeLine(first, null, 0, 3))
        val current = requireNotNull(accepted.resumeLine(second, wifi, 0, 3))
        assertEquals(rejected.copy(previousOnly = true), missing)
        assertTrue(missing.recentDiagnosis(first, null, 2000, 3)!!.previousOnly)
        assertFalse(current.previousOnly)
        assertEquals(accepted.checkedAt, current.checkedAt)
        assertNull(accepted.resumeLine(second, null, 0, 1))
        assertNull(accepted.resumeLine(first, null, 0, 3))
        assertTrue(accepted.resumeLine(second, wifi.copy(registered = false), 0, 3)!!.previousOnly)
        assertFalse(accepted.copy(previousOnly = true).resumeLine(second, wifi, 0, 3)!!.previousOnly)
    }

    @Test fun oldFullChecksRemainHistoricalEvenOnMatchingRoutes() {
        assertFalse(accepted.resumeLine(second, wifi, 0, 3, 121_000L)!!.previousOnly)
        for (now in listOf(121_001L, 600_999L)) {
            val result = accepted.resumeLine(second, wifi, 0, 3, now)
            assertEquals(accepted.copy(previousOnly = true), result)
            assertNull(accepted.resumeLine(second, wifi, 0, 1, now))
        }
        assertNull(accepted.resumeLine(second, wifi, 0, 3, 601_000L))
        assertNull(accepted.resumeLine(second, wifi, 0, 3, 999L))
    }

    @Test fun newerEventsRemainSelectableEvenIfTheSettingsAreOlderThanTwoMinutes() {
        val event = wifi.copy(observedAt = 170_000L, order = 30)
        val historical = requireNotNull(accepted.resumeLine(second, event, 0, 3, 180_000L))
        assertTrue(historical.previousOnly)
        assertTrue(historical.keepEvent(second, event))
        assertTrue(historical.keepEvent(second, event.copy(registered = false)))
        assertFalse(historical.keepEvent(second, event.copy(order = 9)))
        assertFalse(historical.keepEvent(first, event))
        assertFalse(historical.keepEvent(second, event.copy(registered = null)))
        assertEquals(accepted.checkedAt, historical.checkedAt)
    }

    @Test fun aHandoverWithinAServiceReadClearsVoiceWithoutChangingSwitches() {
        val sample = Snapshot(true, true, true, false, true, false)
        assertEquals(sample, sample.afterServices(true, true))
        for (reg in listOf(true, false, null)) for (route in listOf(true, false, null)) {
            if (reg == true && route == true) continue
            val after = Snapshot.parse(sample.afterServices(reg, route).encode())
            assertEquals(0, after.confirmedVoice)
            assertEquals(if (reg == false) false else null, after.registered)
            assertEquals(sample.settings, after.settings)
        }
    }

    @Test fun onlyKeepIdleSubscriptionsOnAnInteractiveDisplay() {
        assertEquals(20_000L, BRIEF_RETURN_MS)
        assertTrue(withinBriefReturn(100L, 20100L))
        assertFalse(withinBriefReturn(100L, 20101L))
        assertFalse(withinBriefReturn(100L, 99L))
        for (mask in 0..15) assertEquals(mask == 11, retainForReturn(
            mask and 1 != 0, mask and 2 != 0, mask and 4 != 0, mask and 8 != 0))
    }

    @Test fun capabilityAlonePreservesOnlyACheckedContinuousBearer() {
        assertTrue(keepListenerState(7L, 10L, 10L))
        assertTrue(keepListenerState(11L, 10L, -1L))
        assertFalse(keepListenerState(null, 10L, 10L))
        assertFalse(keepListenerState(7L, 10L, -1L))
        assertFalse(keepListenerState(7L, 12L, 10L))
    }
}
