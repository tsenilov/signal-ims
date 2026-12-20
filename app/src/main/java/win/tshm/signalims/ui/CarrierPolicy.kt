package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.content.Context
import android.telephony.CarrierConfigManager
import win.tshm.signalims.control.appliedConfig
import win.tshm.signalims.control.Option
import win.tshm.signalims.control.flags

/** Availability flags in the carrier profile, independent of actual IMS registration. */
internal enum class ProfileFlag(private val labelText: () -> String, val key: String) {
    VOLTE({ "VoLTE" }, CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL),
    WIFI({ "VoWiFi" }, CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL),
    VONR({ "VoNR" }, CarrierConfigManager.KEY_VONR_ENABLED_BOOL),
    UT({ localized(R.string.option_ut_services, "Услуги UT") }, CarrierConfigManager.KEY_CARRIER_SUPPORTS_SS_OVER_UT_BOOL);

    val label get() = labelText()

}

internal enum class Policy(private val labelText: () -> String) {
    ALLOWED({ localized(R.string.policy_allowed, "Разрешено") }), BLOCKED({ localized(R.string.policy_disabled, "Отключено") }), UNKNOWN({ localized(R.string.editor_unknown, "Нет данных") });

    val label get() = labelText()

}

internal fun profileFlags(identified: Boolean, read: (String) -> Boolean?): Map<ProfileFlag, Policy> =
    ProfileFlag.entries.associateWith { flag ->
        when (if (identified) read(flag.key) else null) {
            true -> Policy.ALLOWED
            false -> Policy.BLOCKED
            null -> Policy.UNKNOWN
        }
    }

internal fun Map<ProfileFlag, Policy>.bothVoiceBlocked() =
    this[ProfileFlag.VOLTE] == Policy.BLOCKED && this[ProfileFlag.WIFI] == Policy.BLOCKED

internal fun Policy?.voiceSummary() = when (this) {
    Policy.ALLOWED -> localized(R.string.policy_allowed_by_profile, "Доступно в профиле")
    Policy.BLOCKED -> localized(R.string.policy_blocked_by_profile, "Отключено в профиле")
    else -> localized(R.string.policy_unknown_profile, "Профиль неизвестен")
}

// Use the typed Android values. Never expose an arbitrary carrier string or
// report a partial 5G+ mapping as this app's complete display policy.
private val displayPolicies = listOf(Option.NR_PLUS, Option.NR_SIGNAL).associateWith { flags(it.bit) }

private fun observedDisplay(option: Option, value: (String) -> Any?): Boolean? {
    val policy = displayPolicies.getValue(option)
    var matches = true
    for ((key, expected) in policy) {
        val raw = value(key)
        val actual = when {
            key.endsWith("_int_array") -> (raw as? IntArray)?.takeIf { it.size == 4 }?.contentToString()
            key.endsWith("_int") -> (raw as? Int)?.toString()
            key.endsWith("_string") -> (raw as? String)?.takeIf { it.isNotBlank() }
            else -> null
        } ?: return null
        if (actual != expected) matches = false
    }
    return matches
}

private fun Option.readKey() = if (this == Option.ROAM) "carrier_default_wfc_ims_roaming_enabled_bool" else keys.first().removePrefix("!")

internal fun observedOptions(value: (String) -> Any?) = readOptions(null, value)

private fun readOptions(matches: MutableSet<Option>?, value: (String) -> Any?): Map<Option, String> = Option.entries.associateWith { option ->
    val actual = when (option) {
        Option.NR_BOTH, Option.NR_NSA, Option.NR_SA -> {
            val mode = nrPolicy(value(option.readKey()) as? IntArray)
            when (mode) {
                NrPolicy.Unknown -> null
                NrPolicy.Disabled -> false
                NrPolicy.Nsa -> option == Option.NR_NSA
                NrPolicy.Sa -> option == Option.NR_SA
                NrPolicy.Both -> option == Option.NR_BOTH
            }
        }
        // The effective configuration can differ from our template and still
        // display 5G+ or use valid thresholds. This is a comparison, not a switch.
        Option.NR_PLUS, Option.NR_SIGNAL -> return@associateWith when (observedDisplay(option, value)) {
            true -> {
                matches?.add(option)
                localized(R.string.network_display_match, "Как в signal-ims")
            }
            false -> localized(R.string.network_display_other, "Другие значения")
            null -> localized(R.string.editor_unknown, "Нет данных")
        }
        Option.LTE_PLUS, Option.HIDE_LTE_PLUS -> return@associateWith when (value(option.readKey()) as? Boolean) {
            true -> Option.HIDE_LTE_PLUS.title
            false -> Option.LTE_PLUS.title
            null -> localized(R.string.editor_unknown, "Нет данных")
        }
        Option.WIFI_NAME, Option.WIFI_SHORT, Option.WIFI_CALLING -> value(option.readKey()) as? Int
        else -> value(option.readKey()) as? Boolean
    }
    when (actual) {
        true -> localized(R.string.policy_on, "Вкл.")
        false -> localized(R.string.policy_off, "Выкл.")
        is Int -> when (actual) {
            0 -> win.tshm.signalims.control.carrierName
            1 -> Option.WIFI_CALLING.title
            4 -> Option.WIFI_SHORT.title
            6 -> Option.WIFI_NAME.title
            else -> localized(R.string.policy_format_1, "Формат $actual", actual)
        }
        else -> localized(R.string.editor_unknown, "Нет данных")
    }
}

// Read flags and labels from the same CarrierConfig snapshot for each SIM.
private val visibleKeys = (ProfileFlag.entries.map { it.key } + Option.entries.map { it.readKey() } +
    displayPolicies.values.flatMap { it.keys }).distinct().toTypedArray()

@Suppress("DEPRECATION")
internal fun readSummary(context: Context, subId: Int, slot: Int, carrier: String, embedded: Boolean,
                         mcc: String?, country: String?): SimSummary {
    val config = context.appliedConfig(subId, *visibleKeys)
    val profile = profileFlags(config != null) { key -> config?.get(key) as? Boolean }
    val matching = mutableSetOf<Option>()
    return SimSummary(subId, slot, carrier, embedded, profile, readOptions(matching) { config?.get(it) },
        identifyOperator(carrier, mcc, country),
        nr = nrPolicy(config?.getIntArray(CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY)),
        matchingDisplay = matching)
}
