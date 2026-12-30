package win.tshm.signalims.ui

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class RestoreHistoryTest {
    private val first = BootEvent(1, 150L, BootState.STARTED)
    private val written = BootEvent(2, 14_200L, BootState.WRITTEN)
    private val checked = BootEvent(2, 44_350L, BootState.CHECKED)
    private val finished = BootEvent(2, 48_100L, BootState.FINISHED, NoticeKind.RESTORED)

    @Test fun compactViewSeparatesVoiceObservationReadbackAndCompletionOnTheReceiverClock() {
        val history = listOf(
            BootEvent(0, 0L, BootState.RECEIVED), first,
            BootEvent(1, 5_000L, BootState.RETRY, NoticeKind.NEED_WIFI),
            BootEvent(2, 13_900L, BootState.STARTED), BootEvent(2, 14_000L, BootState.SEARCHING),
            written, BootEvent(2, 14_300L, BootState.SETTLING),
            BootEvent(2, 21_600L, BootState.VOICE_READY), checked, finished
        )
        assertEquals(0, history.take(3).latestAttemptIndex())
        val visible = history.drop(history.latestAttemptIndex())
        assertEquals(listOf("Попытка 2", "Поиск беспроводной отладки", "Настройки применены", "Стабилизация модема",
            "На момент проверки · Голос через IMS подтверждён", "Настройки проверены", "Завершено"), visible.map { it.traceLabel(visible) })
        assertEquals(listOf("13,9 с", "14,0 с", "14,2 с", "14,3 с", "21,6 с", "44,4 с", "48,1 с"),
            visible.map { it.elapsedLabel(Locale.forLanguageTag("ru")) })
        assertEquals("—", first.copy(delayMs = null).elapsedLabel(Locale.US))
    }

    @Test fun stageIntervalsUseTheLocaleAndExcludeRetryDelaysAndUnknownClocks() {
        assertEquals("+30,2 с", checked.intervalLabel(written, Locale.forLanguageTag("ru")))
        assertEquals("+30.2 с", checked.intervalLabel(written, Locale.US))
        assertEquals("+3.8 с", finished.intervalLabel(checked, Locale.US))
        for (previous in listOf(null, first, written.copy(delayMs = null), checked,
            checked.copy(delayMs = 44_340L), finished)) {
            assertNull(checked.intervalLabel(previous, Locale.US))
        }
        assertNull(checked.copy(delayMs = null).intervalLabel(written, Locale.US))
        assertNull(written.copy(state = BootState.STARTED).intervalLabel(first, Locale.US))
    }

    @Test fun olderAttemptsKeepTheirCombinedResultWithoutBorrowingAnotherReadback() {
        val legacy = requireNotNull(BootEvent.decode("1|21000|FINISHED|RESTORED"))
        val history = listOf(first, legacy, written, checked, finished)
        assertEquals("Настройки проверены", legacy.traceLabel(history))
        assertEquals("Настройки проверены", checked.traceLabel(history))
        assertEquals("Завершено", finished.traceLabel(history))
        assertTrue(history.none { it.traceLabel(history).contains("IMS") })
    }

    @Test fun startingDiscoveryAndSchedulingARetryHaveDifferentExplanations() {
        val searching = first.copy(state = BootState.WAITING, reason = NoticeKind.NEED_DEBUG)
        val retry = searching.copy(state = BootState.RETRY)
        assertEquals(first.copy(state = BootState.SEARCHING).traceLabel(), searching.traceLabel())
        assertTrue(searching.copy(reason = NoticeKind.NEED_WIFI).traceLabel().startsWith("Ожидание"))
        assertTrue(retry.traceLabel().contains("недоступна"))
        assertTrue(retry.traceLabel().contains("повтор"))
        assertFalse(retry.traceLabel().contains("NEED_DEBUG"))
        assertTrue(retry.copy(reason = NoticeKind.CHECK_SETTINGS).traceLabel().contains("обновления"))
        assertFalse(finished.copy(reason = NoticeKind.CHECK_SETTINGS).traceLabel().contains("обновления"))
    }

    @Test fun failedReadbackAndAndroidRestoreDoNotClaimAnAppWriteOrImsStatus() {
        for (kind in listOf(NoticeKind.CURRENT, NoticeKind.SYSTEM_RESTORED, NoticeKind.MISMATCH,
            NoticeKind.READBACK_MISSING, NoticeKind.UNVERIFIED, null)) {
            val text = finished.copy(reason = kind).traceLabel()
            assertFalse(text.contains("IMS"))
            assertNotEquals(written.traceLabel(), text)
            assertNotEquals(checked.traceLabel(), text)
        }
    }

    @Test fun aTimedObservationDistinguishesNegativeUnknownAndRegisteredWithoutVoice() {
        fun label(state: BootState) = checked.copy(state = state).traceLabel()
        assertEquals("На момент проверки · IMS · Нет регистрации", label(BootState.UNREGISTERED))
        assertEquals("На момент проверки · IMS · Нет данных", label(BootState.IMS_UNKNOWN))
        assertTrue(label(BootState.VOICE_UNCONFIRMED).contains("Есть регистрация"))
    }
}
