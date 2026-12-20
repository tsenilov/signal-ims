package win.tshm.signalims.control

import android.os.Parcel
import android.os.PersistableBundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import win.tshm.signalims.ui.quickMask

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
internal class ProfileBundleTest {
    private val token = "b".repeat(32)
    private fun roundTrip(bundle: PersistableBundle): PersistableBundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writePersistableBundle(bundle)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readPersistableBundle())
        } finally { parcel.recycle() }
    }

    @Suppress("DEPRECATION")
    @Test fun presetSurvivesAndroidParcelWithExactTypesAndOwner() {
        val plan = Plan.session(quickMask)
        val actual = roundTrip(plan.toBundle(token))
        assertEquals(plan.values().keys + STAMP, actual.keySet())
        assertEquals(token,actual.getString(STAMP))
        assertTrue(actual.getBoolean("carrier_volte_available_bool"))
        assertTrue(actual.getBoolean("carrier_wfc_ims_available_bool"))
        assertFalse(actual.getBoolean("hide_enhanced_4g_lte_bool", true))
        assertEquals(6,actual.getInt("wfc_spn_format_idx_int"))
        assertFalse(actual.keySet().any { "roaming" in it || "cross_sim" in it || "emergency" in it })
        val layer = actual.keySet().associateWith { actual.get(it).toString() }
        assertTrue(Layers(emptyMap(),layer).matches(token, plan))
        assertFalse(Layers(emptyMap(),layer - STAMP).matches(token,plan))
    }
    @Test fun everySingleOptionLeavesAllUnselectedKeysAlone() {
        for (option in Option.entries) {
            val plan = Plan.session(option.bit)
            val actual = roundTrip(plan.toBundle(token))
            assertEquals(plan.values().keys + STAMP, actual.keySet())
        }
        assertThrows(IllegalArgumentException::class.java) { Plan.session(3).toBundle("") }
    }

    @Test fun nrAndVideoParcelUseAndroidTypesAndExactContent() {
        val plan = Plan.session(Option.NR_BOTH.bit or Option.NR_SIGNAL.bit or Option.NR_PLUS.bit or Option.VT.bit)
        val actual = roundTrip(plan.toBundle(token))
        assertArrayEquals(intArrayOf(1, 2), actual.getIntArray(NR_MODES))
        assertArrayEquals(intArrayOf(-128, -118, -108, -98), actual.getIntArray(NR_THRESHOLDS))
        assertEquals(110000, actual.getInt(NR_BANDWIDTH))
        assertEquals("connected_mmwave:5G_Plus,connected:5G", actual.getString(NR_ICONS))
        assertTrue(actual.getBoolean(VIDEO_CALLS))
        assertEquals(plan.values() + (STAMP to token), actual.keySet().associateWith(actual::carrierValue))
        assertEquals(extensionFingerprint(plan.values()::get), extensionFingerprint(actual::carrierValue))
        actual.putString(NR_MODES, "[1, 2]")
        assertThrows(IllegalStateException::class.java) { actual.carrierValue(NR_MODES) }
    }
    @Test fun oldLabelAndNewLabelRemainDistinctOnRollback() {
        val label = "wfc_spn_format_idx_int"
        val mask = Option.WIFI_NAME.bit
        assertEquals(4,roundTrip(Plan(mask,false).toBundle(token)).getInt(label))
        assertEquals(6,roundTrip(Plan.session(mask).toBundle(token)).getInt(label))
    }
}
