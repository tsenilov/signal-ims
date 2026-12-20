package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

internal class VoiceHeaderTest {
    @Test fun megafonVoiceMovesFromLteToWifiWithoutClaimingBothAtOnce() {
        assertEquals("Нет регистрации IMS", Snapshot.parse("SIGNAL1 10000").voiceTitle())
        assertEquals("Голос по 4G", Snapshot.parse("SIGNAL1 10110").voiceTitle())
        assertEquals("Голос по Wi-Fi", Snapshot.parse("SIGNAL1 11101").voiceTitle())
        assertEquals("IMS зарегистрирован", Snapshot.parse("SIGNAL1 111??").voiceTitle())
        assertEquals("Статус неизвестен", Snapshot.parse("SIGNAL1 11?11").voiceTitle())
    }

    @Test fun selectedOptionsNeverStandInForLiveRegistration() {
        val stale = LineState(1, true, true, false, profileCode = Plan.session(quickMask).code,
            lteVoice = true, wifiVoice = true, nrVoice = true)
        assertEquals(0, stale.activeVoiceMask(false))
        val current = stale.copy(registered = true, lteVoice = false, nrVoice = false)
        assertEquals(Option.WIFI.bit, current.activeVoiceMask(false))
        assertEquals(0, current.activeVoiceMask(true))
        assertEquals(0, current.copy(blocked = NO_WIFI).activeVoiceMask(false))
        assertEquals(0, current.copy(registered = null).activeVoiceMask(false))
    }

    @Test fun externalAndroidValuesAreNotTheSelectedPreset() {
        val values = mapOf("carrier_volte_available_bool" to true, "carrier_wfc_ims_available_bool" to false,
            "editable_wfc_roaming_mode_bool" to true, "carrier_default_wfc_ims_roaming_enabled_bool" to false,
            "wfc_spn_format_idx_int" to 4, "show_4g_for_lte_data_icon_bool" to true)
        val rows = observedOptions(values::get)
        assertEquals(Option.entries.size,rows.size)
        assertEquals("Вкл.",rows[Option.LTE])
        assertEquals("Выкл.",rows[Option.WIFI])
        assertEquals("Выкл.",rows[Option.ROAM])
        assertEquals("Нет данных",rows[Option.NR])
        assertEquals("Оператор Wi-Fi",rows[Option.WIFI_NAME])
        assertEquals("Вкл.",rows[Option.FOUR_G])
    }

    @Test fun foreignProfileIsRecognizedIndependentlyOfTranslation() {
        assertThrows(ExternalProfile::class.java) { Check.parse("PROFILE1 FOREIGN") }
        val state = LineState(1,true,true,true,profileError = ExternalProfile().message,externalProfile = true)
        assertFalse(state.editableProfile())
        assertFalse(state.quickApply(quickMask))
    }
    @Test fun probeIsSeparateFromAWriteAndDoesNotClaimSuccess() {
        val key = java.util.UUID.randomUUID().toString()
        assertFalse(supportCommand(key).contains("request"))
        assertTrue(supportCommand(key).contains("-e check read -e probe $key "))
        assertThrows(IllegalArgumentException::class.java) { supportCommand("wrong") }
        val sample = "INSTRUMENTATION_RESULT: signal=PROBE_3_3_OCCUPIED\nINSTRUMENTATION_CODE: -1"
        assertTrue(probeReport(sample, true).contains("не проверялось"))
        assertTrue(probeReport(sample.replace("_3_3_", "_0_3_"), true).contains("недоступен"))
        assertTrue(probeReport(sample + "\n" + sample, true).contains("Не удалось"))
        assertFalse(probeReport(sample.replace("OCCUPIED","garbage"), true).contains("Метод доступен"))
        assertThrows(ControlError::class.java) { checkInstrumentation(sample) }
    }
}
