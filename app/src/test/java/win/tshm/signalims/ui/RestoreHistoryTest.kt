package win.tshm.signalims.ui

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class RestoreHistoryTest {
    private val first = BootEvent(1, 150L, BootState.STARTED)
    private val written = BootEvent(2, 14_200L, BootState.WRITTEN)
    private val checked = BootEvent(2, 44_350L, BootState.FINISHED, NoticeKind.RESTORED)

    @Test fun compactViewKeepsBothWriteAndReadbackOnTheReceiverClock() {
        val history = listOf(
            BootEvent(0, 0L, BootState.RECEIVED), first,
            BootEvent(1, 5_000L, BootState.RETRY, NoticeKind.NEED_WIFI),
            BootEvent(2, 13_900L, BootState.STARTED), written, checked
        )
        assertEquals(0, history.take(3).latestAttemptIndex())
        val visible = history.drop(history.latestAttemptIndex())
        assertEquals(listOf("Попытка 2", "Настройки применены", "Настройки проверены"), visible.map { it.traceLabel() })
        assertEquals(listOf("13,9 с", "14,2 с", "44,4 с"), visible.map { it.elapsedLabel(Locale.forLanguageTag("ru")) })
        assertEquals("—", first.copy(delayMs = null).elapsedLabel(Locale.US))
    }

    @Test fun startingDiscoveryAndSchedulingARetryHaveDifferentExplanations() {
        val searching = first.copy(state = BootState.WAITING, reason = NoticeKind.NEED_DEBUG)
        val retry = searching.copy(state = BootState.RETRY)
        assertTrue(searching.traceLabel().contains("Поиск"))
        assertTrue(retry.traceLabel().contains("недоступна"))
        assertTrue(retry.traceLabel().contains("повтор"))
        assertFalse(retry.traceLabel().contains("NEED_DEBUG"))
        assertTrue(retry.copy(reason = NoticeKind.CHECK_SETTINGS).traceLabel().contains("обновления"))
        assertFalse(checked.copy(reason = NoticeKind.CHECK_SETTINGS).traceLabel().contains("обновления"))
    }

    @Test fun failedReadbackAndAndroidRestoreDoNotClaimAnAppWriteOrImsStatus() {
        for (kind in listOf(NoticeKind.CURRENT, NoticeKind.SYSTEM_RESTORED, NoticeKind.MISMATCH,
            NoticeKind.READBACK_MISSING, NoticeKind.UNVERIFIED, null)) {
            val text = checked.copy(reason = kind).traceLabel()
            assertFalse(text.contains("IMS"))
            assertNotEquals(written.traceLabel(), text)
            assertNotEquals(checked.traceLabel(), text)
        }
    }
}
