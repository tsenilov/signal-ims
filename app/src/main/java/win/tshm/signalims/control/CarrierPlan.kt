package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.security.MessageDigest

internal const val NR_MODE_MASK = 16384 or 32768 or 65536
internal const val NR_MODES = "carrier_nr_availabilities_int_array"
internal const val NR_ICONS = "5g_icon_configuration_string"
internal const val NR_BANDWIDTH = "nr_advanced_threshold_bandwidth_khz_int"
internal const val NR_THRESHOLDS = "5g_nr_ssrsrp_thresholds_int_array"
internal const val VIDEO_CALLS = "carrier_vt_available_bool"
internal const val LTE_HIDE = "hide_lte_plus_data_icon_bool"
internal const val WFC_FORMAT = "wfc_spn_format_idx_int"
internal const val WIFI_LABEL_MASK = 4096 or (1 shl 21) or (1 shl 22)
internal const val LTE_PLUS_MASK = (1 shl 23) or (1 shl 24)
private const val LEGACY_MASK = 8191
private const val VOICE_LABEL = 8192
private const val EXTENDED_WIRE = 1 shl 20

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
    WIFI_NAME(4096, { carrierName + " VoWiFi" }, { localized(R.string.option_carrier_label_for_wi_fi_calls, "Формат имени оператора при звонках по Wi-Fi") }, WFC_FORMAT),
    WIFI_SHORT(1 shl 21, { carrierName + " Wi-Fi" }, { wifiLabelHelp }, WFC_FORMAT),
    WIFI_CALLING(1 shl 22, { carrierName + " Wi-Fi Calling" }, { wifiLabelHelp }, WFC_FORMAT),
    LTE_PLUS(1 shl 23, { localized(R.string.plus_show, "Показывать LTE+ при наличии") }, { plusHelp }, "!$LTE_HIDE"),
    HIDE_LTE_PLUS(1 shl 24, { localized(R.string.plus_hide, "Скрывать LTE+") }, { plusHelp }, LTE_HIDE),
    NR_BOTH(16384, { localized(R.string.option_nr_both, "5G NSA + SA") },
        { localized(R.string.option_nr_both_hint, "Разрешить оба режима 5G") }, NR_MODES),
    NR_NSA(32768, { localized(R.string.option_nr_nsa, "Только 5G NSA") },
        { localized(R.string.option_nr_nsa_hint, "5G с опорой на сеть 4G") }, NR_MODES),
    NR_SA(65536, { localized(R.string.option_nr_sa, "Только 5G SA") },
        { localized(R.string.option_nr_sa_hint, "Автономная сеть 5G") }, NR_MODES),
    NR_PLUS(131072, { localized(R.string.option_nr_plus, "Значок 5G+") },
        { localized(R.string.option_nr_plus_hint, "Для расширенного 5G при подключении") }, NR_ICONS, NR_BANDWIDTH),
    NR_SIGNAL(262144, { localized(R.string.nr_bars_title, "Деления сигнала 5G") },
        { localized(R.string.option_nr_signal_hint, "Изменить шкалу индикатора сети") }, NR_THRESHOLDS),
    VT(524288, { localized(R.string.option_vt, "Видеозвонки оператора") },
        { localized(R.string.option_vt_hint, "Видеосвязь через приложение «Телефон»") }, VIDEO_CALLS);

    val title get() = titleText()
    val hint get() = hintText()

    fun toggle(mask: Int, on: Boolean): Int {
        if (!on) return mask and bit.inv()
        if (bit and WIFI_LABEL_MASK != 0) return (mask and WIFI_LABEL_MASK.inv()) or bit
        if (bit and LTE_PLUS_MASK != 0) return (mask and LTE_PLUS_MASK.inv()) or bit
        if (bit and NR_MODE_MASK != 0) return (mask and NR_MODE_MASK.inv()) or bit
        return (mask or bit) and when (this) {
            FOUR_G -> FOUR_LTE.bit.inv()
            FOUR_LTE -> FOUR_G.bit.inv()
            else -> -1
        }
    }
}

internal val carrierName get() = localized(R.string.display_carrier, "Оператор")
internal val wifiLabelHelp get() = localized(R.string.display_wifi_help, "Примеры показывают имя оператора при звонках по Wi-Fi. Текст зависит от Android. Выбор подписи не меняет способ звонка.")
internal val plusHelp get() = localized(R.string.plus_help, "Меняется только значок. Android решает, когда показать плюс. Эта настройка не включает агрегацию частот и не меняет скорость.")

internal const val STAMP = "win.tshm.signalims.owner_string"
internal val tokenPattern = Regex("[0-9a-f]{32}")
internal val hashPattern = Regex("[0-9a-f]{64}")
private val allOptions = Option.entries.fold(0) { bits, option -> bits or option.bit }
// Keep each generation's key set stable for backups created before an upgrade.
internal val profileKeys = Option.entries.filter { it.bit <= LEGACY_MASK }
    .flatMap { option -> option.keys.map { it.removePrefix("!") } }.distinct().sorted()
internal val extensionKeys = listOf(NR_MODES, NR_ICONS, NR_BANDWIDTH, NR_THRESHOLDS, VIDEO_CALLS).sorted()

internal fun flags(mask: Int): Map<String, String> {
    require(mask != 0 && mask and allOptions == mask && mask and 1536 != 1536)
    require((mask and WIFI_LABEL_MASK).countOneBits() <= 1)
    require((mask and LTE_PLUS_MASK).countOneBits() <= 1)
    require((mask and NR_MODE_MASK).countOneBits() <= 1)
    return buildMap {
        for (option in Option.entries) if ((option.bit and mask) != 0) {
            for (key in option.keys) put(key.removePrefix("!"), when {
                key == NR_MODES -> when (option) {
                    Option.NR_BOTH -> "[1, 2]"
                    Option.NR_NSA -> "[1]"
                    Option.NR_SA -> "[2]"
                    else -> error("Invalid NR mode")
                }
                key == NR_THRESHOLDS -> "[-128, -118, -108, -98]"
                // Only classify a connected advanced cell. Never add bands,
                // override PCO, or display 5G for an idle LTE-only attachment.
                key == NR_ICONS -> "connected_mmwave:5G_Plus,connected:5G"
                key == NR_BANDWIDTH -> "110000"
                key == WFC_FORMAT -> if (option == Option.WIFI_CALLING) "1" else "4"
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

// Only new plans need a second baseline. Length framing also distinguishes
// a missing string from an empty one or a literal "-" in the carrier config.
internal fun extensionFingerprint(read: (String) -> String?): String {
    return hashKeys(extensionKeys, read)
}

// v3 preserves the v2 hash even while a 5G/VT overlay hides its original values.
// The independent LTE+ hash can be captured before removing that overlay.
internal val extensionPattern = Regex("[0-9a-f]{64}(:[0-9a-f]{64})?")
internal fun String?.hasPlusBase() = this?.contains(':') == true
internal fun validExtension(extension: String?, vararg plans: Plan?): Boolean =
    (extension == null || extensionPattern.matches(extension)) &&
        plans.none { (it?.extended == true && extension == null) || (it?.hasPlus == true && !extension.hasPlusBase()) }

internal fun plusFingerprint(read: (String) -> String?) = hashKeys(listOf(LTE_HIDE), read)
internal fun snapshotFingerprint(read: (String) -> String?) = extensionFingerprint(read) + ":" + plusFingerprint(read)
internal fun String.matchesBaseline(read: (String) -> String?) =
    this == if (hasPlusBase()) snapshotFingerprint(read) else extensionFingerprint(read)

private fun hashKeys(keys: List<String>, read: (String) -> String?): String {
    val data = keys.joinToString("\n") { key ->
        val value = read(key)
        key + "=" + (value?.let { it.length.toString() + ":" + it } ?: "-")
    }
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
}

// Keep the exact old label (format 4) for ownership checks and rollback. New plans
// can request Android's operator + VoWiFi format (6) without reinterpreting a v1 backup.
internal data class Plan(val mask: Int, val persistent: Boolean, val voiceLabel: Boolean = false) {
    init {
        flags(mask)
        require(!voiceLabel || mask and Option.WIFI_NAME.bit != 0)
    }
    fun values() = if (voiceLabel) flags(mask) + (WFC_FORMAT to "6") else flags(mask)
    val selection get() = if (!voiceLabel && mask and Option.WIFI_NAME.bit != 0)
        Option.WIFI_SHORT.toggle(mask, true) else mask
    val hasPlus get() = mask and LTE_PLUS_MASK != 0
    val extended get() = mask and (LEGACY_MASK or WIFI_LABEL_MASK).inv() != 0
    val code get() = (if (persistent) 1 else -1) *
        (mask + (if (voiceLabel) VOICE_LABEL else 0) + (if (extended) EXTENDED_WIRE else 0))
    companion object {
        fun session(mask: Int) = Plan(mask, false, mask and Option.WIFI_NAME.bit != 0)
        fun decode(code: Int): Plan? {
            if (code == 0) return null
            require(code != Int.MIN_VALUE)
            val packed = kotlin.math.abs(code)
            val plan = Plan(packed and allOptions, code > 0, packed and VOICE_LABEL != 0)
            require(plan.code == code)
            return plan
        }
    }
}

internal data class ProfileRecord(
    val token: String, val base: String, val applied: Plan?, val next: Plan?, val pending: Boolean,
    val initial: Settings, val extension: String? = null,
) {
    init {
        require(tokenPattern.matches(token) && hashPattern.matches(base))
        require(validExtension(extension, applied, next))
        require(if (pending) applied != null || next != null else applied != null && next == null)
    }
    fun encode() = listOfNotNull(if (extension == null) "1" else if (extension.hasPlusBase()) "3" else "2", token, base, applied?.code ?: 0,
        next?.code ?: 0, if (pending) 1 else 0, initial.bits, extension).joinToString(" ")
    companion object {
        fun parse(text: String): ProfileRecord {
            val p = text.split(" ")
            require(((p.size == 7 && p[0] == "1") || (p.size == 8 && p[0] in setOf("2", "3"))) && p[5] in setOf("0","1"))
            return ProfileRecord(p[1], p[2], Plan.decode(p[3].toInt()), Plan.decode(p[4].toInt()),
                p[5] == "1", Settings.decode(p[6].toInt()), p.getOrNull(7)).also { require(it.encode() == text) }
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
