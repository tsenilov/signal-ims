package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.content.Context
import android.telephony.CarrierConfigManager
import win.tshm.signalims.control.appliedConfig
import win.tshm.signalims.control.Option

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

// These are readings of individual Android flags, never presets or user switches.
internal fun observedOptions(value: (String) -> Any?): Map<Option, String> = Option.entries.associateWith { option ->
    val key = when (option) {
        Option.ROAM -> "carrier_default_wfc_ims_roaming_enabled_bool"
        else -> option.keys.first()
    }
    when (val actual = value(key)) {
        true -> localized(R.string.policy_on, "Вкл.")
        false -> localized(R.string.policy_off, "Выкл.")
        is Int -> if (option == Option.WIFI_NAME) when (actual) {
            0 -> localized(R.string.policy_default, "Стандартный")
            else -> localized(R.string.policy_format_1, "Формат $actual", actual)
        } else localized(R.string.editor_unknown, "Нет данных")
        else -> localized(R.string.editor_unknown, "Нет данных")
    }
}

// Read flags and labels from the same CarrierConfig snapshot for each SIM.
private val visibleKeys = (ProfileFlag.entries.map { it.key } + Option.entries.map { option ->
    if (option == Option.ROAM) "carrier_default_wfc_ims_roaming_enabled_bool" else option.keys.first()
} + CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY).distinct().toTypedArray()

@Suppress("DEPRECATION")
internal fun readSummary(context: Context, subId: Int, slot: Int, carrier: String, embedded: Boolean,
                         mcc: String?, country: String?): SimSummary {
    val config = context.appliedConfig(subId, *visibleKeys)
    val profile = profileFlags(config != null) { key -> config?.get(key) as? Boolean }
    return SimSummary(subId, slot, carrier, embedded, profile, observedOptions { config?.get(it) },
        identifyOperator(carrier, mcc, country),
        nr = nrPolicy(config?.getIntArray(CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY)))
}
