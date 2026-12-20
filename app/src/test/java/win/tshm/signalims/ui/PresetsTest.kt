package win.tshm.signalims.ui

import android.provider.Settings
import android.telephony.SubscriptionManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import win.tshm.signalims.R
import win.tshm.signalims.control.Option
import win.tshm.signalims.control.Plan

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class PresetsTest {
    @Test fun draftsAreLocalAndChangesCannotOverwriteANewerSelection() {
        val app = RuntimeEnvironment.getApplication()
        val previous = Presets.load(app)
        val saved = listOf(Preset("Home & <Wi-Fi>", quickMask),
            Preset("Две SIM", Option.CROSS.bit or Option.NR_BOTH.bit or Option.WIFI_SHORT.bit or Option.LTE_PLUS.bit))
        Presets.save(app, previous, saved)
        assertEquals(saved, Presets.load(app))
        assertTrue(saved.first().usable(false))
        assertFalse(saved.last().usable(false))
        assertTrue(saved.last().usable(true))
        assertThrows(IllegalStateException::class.java) { Presets.save(app, emptyList(), emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { Presets.save(app, saved, saved + saved.first()) }
        assertEquals(saved, Presets.load(app))
        Presets.save(app, saved, emptyList())
        assertTrue(Presets.load(app).isEmpty())
    }

    @Test fun incompatibleOrEmptyMasksAndBadNamesAreRejected() {
        for (invalid in listOf(0, -1, Option.NR_SA.bit or Option.NR_NSA.bit,
            Option.HIDE_LTE_PLUS.bit or Option.LTE_PLUS.bit, Option.WIFI_NAME.bit or Option.WIFI_SHORT.bit)) {
            assertThrows(IllegalArgumentException::class.java) { Preset("Test", invalid) }
        }
        for (bad in listOf("", " ", "a\nb", "X\u202eabc", "A".repeat(41))) assertFalse(validPresetName(bad))
        val old = Plan(Option.WIFI_NAME.bit, false)
        val restored = Preset("Old", old.selection)
        assertEquals(old.values(), Plan.session(restored.mask).values())
    }

    @Test fun unknownModeIsNeverPresentedAsAPreference() {
        assertEquals(R.string.editor_unknown, preferenceLabel(null))
        assertEquals(R.string.editor_unknown, preferenceLabel(4))
        assertEquals(R.string.route_wifi_only, preferenceLabel(0))
        assertEquals(R.string.route_mobile, preferenceLabel(1))
        assertEquals(R.string.route_wifi, preferenceLabel(2))
    }

    @Test fun bothSystemDestinationsAreRestrictedToSettingsAndTheSelectedSim() {
        assertThrows(IllegalArgumentException::class.java) { callingSettings(-1) }
        val screens = callingSettings(23)
        assertEquals(2, screens.size)
        screens.forEach {
            assertEquals("com.android.settings", it.getPackage())
            assertEquals(23, it.getIntExtra(Settings.EXTRA_SUB_ID, -1))
            assertEquals(23, it.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1))
        }
    }
}
