package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized

// Stable names, never translated strings or generated resource IDs, go to disk.
internal enum class NoticeKind {
    RESTORED, CURRENT, MISMATCH, READBACK_MISSING, LTE_OFF, WIFI_OFF,
    NO_PERMISSION,
    SYSTEM_RESTORED,
    NEED_WIFI,
    NEED_DEBUG,
    IN_CALL,
    NO_SIM,
    LOADING,
    CHECK_SETTINGS,
    UNVERIFIED,
    MISSING_SIM,
    INTERRUPTED,
    NO_ADB,
    UNSUPPORTED,
    REJECTED,
    WRITE_ERROR,
    UNCHANGED,
    PARTIAL,
    STALE,
    CONFLICT,
    FOREIGN,
    UNKNOWN,
    LEGACY_DENIED,
}

internal fun Exception.notice() = Notice(when (this) {
    is SettingIgnored -> if (service == "VoLTE") NoticeKind.LTE_OFF else NoticeKind.WIFI_OFF
    is ExternalProfile -> NoticeKind.FOREIGN
    is ControlError -> kind ?: NoticeKind.CHECK_SETTINGS
    else -> NoticeKind.UNKNOWN
})

internal fun atBootCheck(status: String) =
    localized(R.string.trace_at_check, "На момент проверки · $status", status)

internal data class Notice(val kind: NoticeKind, val slot: Int? = null, val live: Snapshot? = null) {
    fun encode() = "v1|${kind.name}|${slot ?: 0}|${live?.encode().orEmpty()}"

    companion object {
        fun decode(raw: String?): Notice? {
            val parts = raw?.split('|') ?: return null
            if (parts.size != 4 || parts[0] != "v1") return null
            val kind = NoticeKind.entries.firstOrNull { it.name == parts[1] } ?: return null
            val slot = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val live = if (parts[3].isEmpty()) null else try {
                Snapshot.parse(parts[3])
            } catch (_: ControlError) { return null }
            return Notice(kind, slot.takeIf { it > 0 }, live)
        }
    }

    fun render(): String {
        val voice = atBootCheck(live?.registrationStatus() ?: localized(R.string.boot_ims_unknown, "IMS · Нет данных"))
        val message = when (kind) {
            NoticeKind.RESTORED -> localized(R.string.boot_settings_restored, "Настройки восстановлены") + ". $voice"
            NoticeKind.CURRENT -> localized(R.string.boot_settings_already_applied, "Настройки уже действовали") + ". $voice"
            NoticeKind.READBACK_MISSING -> localized(R.string.boot_read_missing,
                "Не удалось сверить настройки звонков. Обновите статус SIM.") + " $voice"
            NoticeKind.MISMATCH -> localized(R.string.boot_check_android_call_settings_1, "Проверьте переключатели звонков в Android. $voice", voice)
            NoticeKind.LTE_OFF, NoticeKind.WIFI_OFF -> {
                val service = if (kind == NoticeKind.LTE_OFF) "VoLTE" else "VoWiFi"
                localized(R.string.access_android_left_1_off_check_call, "Android оставил $service выключенным. Проверьте настройки звонков и регистрацию IMS.", service)
            }
            NoticeKind.NO_PERMISSION -> localized(R.string.boot_sim_unavailable_grant_phone_permission_and, "Нет доступа к SIM. Разрешите доступ к телефону и проверьте параметры.")
            NoticeKind.SYSTEM_RESTORED -> localized(R.string.boot_android_restored_the_profile_all_selected, "Android восстановил профиль. Все выбранные параметры проверены.")
            NoticeKind.NEED_WIFI -> localized(R.string.boot_connect_to_wi_fi_and_open, "Для восстановления подключитесь к Wi-Fi и откройте signal-ims.")
            NoticeKind.NEED_DEBUG -> localized(R.string.boot_enable_wireless_debugging_and_check_settings, "Включите беспроводную отладку и проверьте настройки в signal-ims.")
            NoticeKind.IN_CALL -> localized(R.string.boot_restore_delayed_during_a_call_check, "Восстановление отложено из-за звонка. Проверьте настройки.")
            NoticeKind.NO_SIM -> localized(R.string.boot_previous_sim_unavailable_nothing_changed, "Прежняя SIM недоступна. Настройки не изменены.")
            NoticeKind.LOADING -> localized(R.string.boot_sim_profile_is_still_loading_check, "Пока не удалось проверить профиль SIM. Проверьте настройки в signal-ims.")
            NoticeKind.CHECK_SETTINGS -> localized(R.string.boot_check_settings, "Проверьте настройки")
            NoticeKind.UNVERIFIED -> localized(R.string.boot_result_unknown_open_signal_ims_and, "Результат неизвестен. Откройте signal-ims и обновите статус SIM.")
            NoticeKind.MISSING_SIM -> localized(R.string.boot_one_of_your_previous_sims_is, "Не удалось подтвердить одну из прежних SIM.")
            NoticeKind.INTERRUPTED -> localized(R.string.boot_check_interrupted_open_signal_ims_to, "Проверка прервана. Откройте signal-ims и проверьте результат.")
            NoticeKind.NO_ADB -> localized(R.string.boot_local_adb_unavailable_check_pairing_and, "Нет соединения с локальным ADB. Проверьте сопряжение и беспроводную отладку.")
            NoticeKind.UNSUPPORTED -> localized(R.string.change_this_android_version_does_not_support, "Эта версия Android не поддерживает доступный способ записи профиля.")
            NoticeKind.REJECTED -> localized(R.string.change_profile_rejected_check_the_active_sim, "Система отклонила параметры профиля. Проверьте активную SIM и обновите данные.")
            NoticeKind.WRITE_ERROR -> localized(R.string.change_no_response_from_android_while_saving, "Сбой при записи профиля. Ответ Android не получен. Нажмите «Обновить».")
            NoticeKind.UNCHANGED -> localized(R.string.change_profile_unchanged_selected_features_were_not, "Android оставил профиль без изменений. Выбранные функции не применены.")
            NoticeKind.PARTIAL -> localized(R.string.change_some_settings_are_unconfirmed_refresh_sim, "Android не подтвердил все параметры. Обновите статус SIM.")
            NoticeKind.STALE -> ProfileTransaction.STALE
            NoticeKind.CONFLICT -> Transaction.CONFLICT
            NoticeKind.FOREIGN -> localized(R.string.change_profile_changed_outside_signal_ims_settings, "Профиль изменён вне signal-ims. Настройки доступны только для чтения.")
            NoticeKind.UNKNOWN -> localized(R.string.access_changes_unconfirmed_refresh_before_trying_again, "Нет подтверждения записи. Обновите данные перед следующей попыткой.")
            NoticeKind.LEGACY_DENIED -> localized(R.string.change_android_blocked_profile_changes_via_adb, WRITE_DENIED_MESSAGE)
        }
        return if (slot != null) "SIM $slot — $message" else message
    }
}

// Keep routine confirmations in history. A change, an uncertain voice route
// or a problem on either SIM still deserves the full combined notification.
internal fun List<Notice>.needsBootNotification() = any {
    when (it.kind) {
        NoticeKind.SYSTEM_RESTORED -> false
        NoticeKind.CURRENT -> (it.live?.confirmedVoice ?: 0) == 0
        else -> true
    }
}
