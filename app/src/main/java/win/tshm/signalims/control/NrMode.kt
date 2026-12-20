package win.tshm.signalims.control

import android.telephony.CarrierConfigManager

// The effective carrier policy can include Android defaults. Never infer
// coverage, IMS registration or modem capability from an allowed mode.
enum class NrMode { Unknown, Disabled, Nsa, Sa, Both }

internal fun nrMode(modes: IntArray?): NrMode {
    if (modes == null) return NrMode.Unknown
    var nsa = false
    var sa = false
    for (mode in modes) when (mode) {
        CarrierConfigManager.CARRIER_NR_AVAILABILITY_NSA -> nsa = true
        CarrierConfigManager.CARRIER_NR_AVAILABILITY_SA -> sa = true
        else -> return NrMode.Unknown
    }
    return when {
        nsa && sa -> NrMode.Both
        nsa -> NrMode.Nsa
        sa -> NrMode.Sa
        else -> NrMode.Disabled
    }
}
