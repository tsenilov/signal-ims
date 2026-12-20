package win.tshm.signalims.updates

import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadow.api.Shadow
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class UpdateNetworkTest {
    private fun network(vararg transports: Int, unmetered: Boolean = false, internet: Boolean = true) =
        ShadowNetworkCapabilities.newInstance().also { caps ->
            val shadow = Shadow.extract<ShadowNetworkCapabilities>(caps)
            for (type in transports) shadow.addTransportType(type)
            if (internet) shadow.addCapability(NET_CAPABILITY_INTERNET)
            if (unmetered) shadow.addCapability(NET_CAPABILITY_NOT_METERED)
        }

    private fun manualOnly(caps: NetworkCapabilities) {
        assertTrue(UpdateTrigger.MANUAL.allows(caps))
        assertFalse(UpdateTrigger.PANEL.allows(caps))
        assertFalse(UpdateTrigger.BACKGROUND.allows(caps))
    }

    @Test fun mobileDataAllowsExplicitDownloadsAndInstallChecks() {
        manualOnly(network(TRANSPORT_CELLULAR))
        manualOnly(network(TRANSPORT_CELLULAR, unmetered = true))
    }

    @Test fun meteredWifiAndVpnOverMobileRequireAnExplicitTap() {
        manualOnly(network(TRANSPORT_WIFI))
        manualOnly(network(TRANSPORT_VPN, TRANSPORT_CELLULAR))
        manualOnly(network(TRANSPORT_VPN, TRANSPORT_CELLULAR, TRANSPORT_WIFI, unmetered = true))
    }

    @Test fun unmeteredWifiAllowsAllThreePaths() {
        val wifi = network(TRANSPORT_WIFI, unmetered = true)
        for (trigger in UpdateTrigger.entries) assertTrue(trigger.allows(wifi))
    }

    @Test fun localWifiWithNoInternetDoesNotStartAnUpdate() {
        val local = network(TRANSPORT_WIFI, unmetered = true, internet = false)
        for (trigger in UpdateTrigger.entries) {
            assertFalse(trigger.allows(null))
            assertFalse(trigger.allows(local))
        }
        assertEquals(CheckResult.NO_NETWORK, checkFailure(NoUpdateNetwork()))
    }
}
