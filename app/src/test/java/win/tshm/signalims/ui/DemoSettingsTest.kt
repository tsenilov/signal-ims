package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test

class DemoSettingsTest {
    private val saved = DemoSettings()
    private val one = DemoSim.FIRST
    private val two = DemoSim.SECOND

    @Test fun changingOneSlotPreservesTheOther() {
        val edited = saved.toggle(one, Feature.NR)
        assertEquals(saved[two], edited[two])
        assertEquals(listOf(Feature.NR), edited.changesSince(saved, one))
        assertTrue(edited.changesSince(saved, two).isEmpty())
    }

    @Test fun roamingRequiresWifiCalling() {
        assertEquals(saved, saved.toggle(two, Feature.ROAMING))
        val enabled = saved.toggle(two, Feature.WIFI).toggle(two, Feature.ROAMING)
        assertTrue(Feature.ROAMING in enabled[two])
        assertEquals(saved, enabled.toggle(two, Feature.WIFI))
    }

    @Test fun revertedChangesDoNotAppearInPreview() {
        val edited = saved.toggle(one, Feature.LTE).toggle(one, Feature.LTE)
        assertTrue(edited.changesSince(saved, one).isEmpty())
    }
}
