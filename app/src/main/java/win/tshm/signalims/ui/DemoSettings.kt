package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import androidx.compose.runtime.saveable.listSaver

internal enum class Feature(private val titleText: () -> String, private val descriptionText: () -> String) {
    LTE({ "VoLTE" }, { localized(R.string.demo_4g_calls, "Звонки в сети 4G") }),
    WIFI({ "VoWiFi" }, { localized(R.string.editor_wi_fi_calling, "Звонки по Wi-Fi") }),
    NR({ "VoNR" }, { localized(R.string.demo_5g_calls, "Звонки в сети 5G") }),
    ROAMING({ localized(R.string.option_wi_fi_calling_while_roaming, "Wi-Fi в роуминге") }, { localized(R.string.demo_wi_fi_calls_while_roaming, "Звонки по Wi-Fi в гостевой сети") }),
    UT({ localized(R.string.demo_carrier_services_ut, "Услуги оператора (UT)") }, { localized(R.string.option_manage_call_forwarding_and_call_waiting, "Управление переадресацией и ожиданием вызова") });

    val title get() = titleText()
    val description get() = descriptionText()

}

internal enum class DemoSim(val label: String) { FIRST("SIM 1"), SECOND("SIM 2") }

internal data class DemoSettings(
    private val first: Set<Feature> = setOf(Feature.LTE, Feature.WIFI, Feature.UT),
    private val second: Set<Feature> = setOf(Feature.LTE, Feature.NR),
) {
    operator fun get(sim: DemoSim) = when (sim) {
        DemoSim.FIRST -> first
        DemoSim.SECOND -> second
    }

    fun toggle(sim: DemoSim, feature: Feature): DemoSettings {
        val current = this[sim]
        if (feature == Feature.ROAMING && Feature.WIFI !in current) return this
        val updated = when {
            feature !in current -> current + feature
            feature == Feature.WIFI -> current - feature - Feature.ROAMING
            else -> current - feature
        }
        return when (sim) {
            DemoSim.FIRST -> copy(first = updated)
            DemoSim.SECOND -> copy(second = updated)
        }
    }

    fun changesSince(saved: DemoSettings, sim: DemoSim) =
        Feature.entries.filter { (it in this[sim]) != (it in saved[sim]) }

    companion object {
        val saver = listSaver<DemoSettings, Boolean>(
            save = { state -> DemoSim.entries.flatMap { sim -> Feature.entries.map { it in state[sim] } } },
            restore = { flags ->
                val half = Feature.entries.size
                DemoSettings(
                    Feature.entries.filter { flags[it.ordinal] }.toSet(),
                    Feature.entries.filter { flags[half + it.ordinal] }.toSet(),
                )
            },
        )
    }
}
