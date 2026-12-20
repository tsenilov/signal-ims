package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.ControlState
import win.tshm.signalims.control.Option

class GuideTest {
    @Test fun simMessagesStayOnTheRightSubscription() {
        val state = ControlState(message = "done", messageSubId = 12)
        assertNull(state.messageFor(3))
        assertEquals("done", state.messageFor(12))
        assertEquals("done", state.copy(messageSubId = null).messageFor(3))
    }

    @Test fun voiceAdviceReflectsProfileAndDraft() {
        val voice = Option.NR.bit
        assertNotNull(nrAdvice(voice, voice, NrPolicy.Nsa))
        assertNull(nrAdvice(0, 0, NrPolicy.Nsa))
        assertNull(nrAdvice(voice, voice, NrPolicy.Unknown))
        assertNull(nrAdvice(voice or Option.NR_BOTH.bit, voice, NrPolicy.Nsa))
        assertNotNull(nrAdvice(voice, voice or Option.NR_SA.bit, NrPolicy.Sa))
        assertEquals(nrVoiceWarning, nrAdvice(voice or Option.NR_NSA.bit, voice, NrPolicy.Both))
    }

    @Test fun termsRequireMatchingRussianSimBrand() {
        for (alias in listOf("Яндекс Сим", "Yandex SIM", "Yandex VoWiFi")) {
            assertEquals("Yandex", identifyOperator(alias, "250", "ru")?.international)
            assertNull(identifyOperator(alias, "401", "ru"))
        }
        assertNull(identifyOperator("Яндекс тест", "250", "ru"))
    }
}
