package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.security.MessageDigest

// Bits and wire keys are part of the v1 recovery format. Never reorder or silently expand a saved plan.
internal enum class Option(val bit: Int, private val titleText: () -> String, private val hintText: () -> String, vararg val keys: String) {
    LTE(1, { "VoLTE" }, { localized(R.string.option_4g_calls_and_the_call_switch, "Звонки по 4G и доступ к переключателю") },
        "carrier_volte_available_bool", "editable_enhanced_4g_lte_bool", "!hide_enhanced_4g_lte_bool",
        "enhanced_4g_lte_on_by_default_bool", "carrier_volte_provisioned_bool", "!carrier_volte_provisioning_required_bool"),
    WIFI(2, { "VoWiFi" }, { localized(R.string.option_wi_fi_calls_on_your_home, "Звонки по Wi-Fi в домашней сети") },
        "carrier_wfc_ims_available_bool", "editable_wfc_mode_bool", "carrier_wfc_ims_provisioned_bool",
        "carrier_default_wfc_ims_enabled_bool"),
    NR(4, { "VoNR" }, { localized(R.string.option_calls_on_standalone_5g, "Звонки в сети 5G SA") }, "vonr_enabled_bool", "vonr_setting_visibility_bool"),
    ROAM(8, { localized(R.string.option_wi_fi_calling_while_roaming, "Wi-Fi в роуминге") }, { localized(R.string.option_additional_charges_may_apply, "Возможна отдельная тарификация") }, "editable_wfc_roaming_mode_bool",
        "carrier_default_wfc_ims_roaming_enabled_bool"),
    UT(16, { localized(R.string.option_ut_services, "Услуги UT") }, { localized(R.string.option_manage_call_forwarding_and_call_waiting, "Управление переадресацией и ожиданием вызова") }, "carrier_supports_ss_over_ut_bool"),
    CROSS(32, { localized(R.string.option_calls_via_the_other_sim, "Звонки через вторую SIM") }, { localized(R.string.option_may_use_data_from_the_other, "Может расходовать трафик другой SIM") },
        "carrier_cross_sim_ims_available_bool", "enable_cross_sim_calling_on_opportunistic_data_bool"),
    IMS(64, { localized(R.string.option_ims_status, "Статус IMS") }, { localized(R.string.option_show_registration_in_android_settings, "Показывать регистрацию в настройках Android") }, "show_ims_registration_status_bool"),
    APN(128, { localized(R.string.option_add_apns, "Добавление APN") }, { localized(R.string.option_allow_manual_access_point_setup, "Разрешить создание точек доступа вручную") }, "allow_adding_apns_bool"),
    RADIO(256, { localized(R.string.option_network_type, "Тип сети") }, { localized(R.string.option_show_even_on_wi_fi, "Показывать даже при подключении к Wi-Fi") }, "always_show_data_rat_icon_bool"),
    FOUR_G(512, { localized(R.string.option_4g_instead_of_lte, "4G вместо LTE") }, { localized(R.string.option_change_the_status_bar_label, "Заменить обозначение в строке состояния") }, "show_4g_for_lte_data_icon_bool",
        "!show_4glte_for_lte_data_icon_bool"),
    FOUR_LTE(1024, { "4G LTE" }, { localized(R.string.option_show_the_full_label, "Показывать полное обозначение") }, "show_4glte_for_lte_data_icon_bool",
        "!show_4g_for_lte_data_icon_bool"),
    WIFI_ICON(2048, { localized(R.string.option_vowifi_icon, "Значок VoWiFi") }, { localized(R.string.option_show_wi_fi_calling, "Показывать звонки по Wi-Fi") }, "show_wifi_calling_icon_in_status_bar_bool"),
    WIFI_NAME(4096, { localized(R.string.option_vowifi_in_network_name, "VoWiFi в названии сети") }, { localized(R.string.option_carrier_label_for_wi_fi_calls, "Формат имени оператора при звонках по Wi-Fi") }, "wfc_spn_format_idx_int");

    val title get() = titleText()
    val hint get() = hintText()

    fun toggle(mask: Int, on: Boolean): Int {
        if (!on) return mask and bit.inv()
        return (mask or bit) and when (this) {
            FOUR_G -> FOUR_LTE.bit.inv()
            FOUR_LTE -> FOUR_G.bit.inv()
            else -> -1
        }
    }
}

internal const val STAMP = "win.tshm.signalims.owner_string"
internal val tokenPattern = Regex("[0-9a-f]{32}")
internal val hashPattern = Regex("[0-9a-f]{64}")
internal val profileKeys = Option.entries.flatMap { it.keys.map { k -> k.removePrefix("!") } }.distinct().sorted()

internal fun flags(mask: Int): Map<String, String> {
    require(mask in 1..8191 && (mask and 1536) != 1536)
    return buildMap {
        for (option in Option.entries) if ((option.bit and mask) != 0) {
            for (key in option.keys) put(key.removePrefix("!"), when {
                key.endsWith("_int") -> "4"
                key.startsWith("!") -> "false"
                else -> "true"
            })
        }
    }
}

internal fun fingerprint(read: (String) -> String?): String {
    val data = profileKeys.joinToString("\n") { key -> key + "=" + (read(key) ?: "-") }
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
}

// Keep the exact old label (format 4) for ownership checks and rollback. New plans
// can request Android's operator + VoWiFi format (6) without reinterpreting a v1 backup.
private const val VOICE_LABEL = 8192
internal data class Plan(val mask: Int, val persistent: Boolean, val voiceLabel: Boolean = false) {
    init {
        flags(mask)
        require(!voiceLabel || mask and Option.WIFI_NAME.bit != 0)
    }
    fun values() = if (voiceLabel) flags(mask) + ("wfc_spn_format_idx_int" to "6") else flags(mask)
    val code get() = (if (persistent) 1 else -1) * (mask + if (voiceLabel) VOICE_LABEL else 0)
    companion object {
        fun session(mask: Int) = Plan(mask, false, mask and Option.WIFI_NAME.bit != 0)
        fun decode(code: Int): Plan? {
            if (code == 0) return null
            require(code in -16383..16383)
            val packed = kotlin.math.abs(code)
            return Plan(packed and 8191, code > 0, packed and VOICE_LABEL != 0)
        }
    }
}

internal data class ProfileRecord(
    val token: String, val base: String, val applied: Plan?, val next: Plan?, val pending: Boolean,
    val initial: Settings,
) {
    init {
        require(tokenPattern.matches(token) && hashPattern.matches(base))
        require(if (pending) applied != null || next != null else applied != null && next == null)
    }
    fun encode() = listOf("1", token, base, applied?.code ?: 0, next?.code ?: 0, if (pending) 1 else 0,
        initial.bits).joinToString(" ")
    companion object {
        fun parse(text: String): ProfileRecord {
            val p = text.split(" ")
            require(p.size == 7 && p[0] == "1" && p[5] in setOf("0","1"))
            return ProfileRecord(p[1], p[2], Plan.decode(p[3].toInt()), Plan.decode(p[4].toInt()),
                p[5] == "1", Settings.decode(p[6].toInt()))
        }
    }
}

// dumpsys is read only in the shell process. No dump, SIM data or unknown value reaches storage.
internal data class Layers(val saved: Map<String, String>, val current: Map<String, String>) {
    fun matches(token: String, plan: Plan?): Boolean {
        if (plan == null) return saved.isEmpty() && current.isEmpty()
        val expected = plan.values() + (STAMP to token)
        return if (plan.persistent) saved == expected && (current.isEmpty() || current == expected)
            else saved.isEmpty() && current == expected
    }

    companion object {
        fun parse(lines: Sequence<String>, slot: Int): Layers {
            var selected = false
            var seen = false
            var section = 0
            var isNull = false
            val maps = listOf(mutableMapOf<String,String>(), mutableMapOf<String,String>())
            for (raw in lines) {
                val line = raw.trim()
                if (line.startsWith("Phone Id = ") || line.startsWith("mNoSimConfig :")) {
                    if (selected) {
                        require(section == 2)
                        return Layers(maps[0], maps[1])
                    }
                    selected = line == "Phone Id = $slot"
                    if (selected) seen = true
                } else if (selected && line.isNotEmpty()) {
                    if (line == "mPersistentOverrideConfigs :" || line == "mPersistentOverrideConfigs : null") {
                        require(section == 0)
                        section = 1
                        isNull = line.endsWith("null")
                    } else if (line == "mOverrideConfigs :" || line == "mOverrideConfigs : null") {
                        require(section == 1)
                        section = 2
                        isNull = line.endsWith("null")
                    } else if (section != 0) {
                        require(!isNull && " = " in line)
                        val key = line.substringBefore(" = ")
                        val value = line.substringAfter(" = ")
                        require(maps[section - 1].put(key, value) == null)
                    }
                }
            }
            error(if (seen) "truncated" else "slot unavailable")
        }
    }
}
