package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
data class Settings(val volte: Boolean, val vowifi: Boolean) {
    internal val bits get() = (if (volte) 1 else 0) or (if (vowifi) 2 else 0)

    internal companion object {
        fun decode(bits: Int): Settings {
            require(bits in 0..3)
            return Settings(bits and 1 != 0, bits and 2 != 0)
        }
    }
}

internal data class Record(val original: Settings, val confirmed: Settings, val pending: Settings? = null) {
    init { require(pending == null || (confirmed.bits xor pending.bits) in listOf(1, 2)) }
    fun matches(current: Settings) = current == confirmed || current == pending
}

internal interface Radio {
    fun read(): Settings
    fun write(expected: Settings, next: Settings)
}

internal interface Store {
    fun load(): Record?
    fun save(value: Record?)
}

internal open class ControlError(message: String, val kind: NoticeKind? = null) : Exception(message) {
    constructor(kind: NoticeKind) : this(Notice(kind).render(), kind)
}
internal class SettingIgnored(val service: String) :
    ControlError(localized(R.string.calls_android_did_not_change_1_check, "Android не изменил $service. Проверьте профиль и текущие настройки звонков.", service))

/**
 * Serialized by the controller. Persist intent BEFORE calling the modem. Even if the process
 * dies between IPC and readback, recovery accepts only the two endpoints of that single step.
 * No retry of a write on timeout. A human must approve recovery after a partial operation.
 */
internal class Transaction(private val radio: Radio, private val store: Store) {
    fun apply(before: Settings, after: Settings) {
        val record = store.load()
        if (record?.pending != null) throw ControlError(localized(R.string.calls_refresh_sim_status_before_changing_call, "Обновите статус SIM перед изменением звонков."))
        if (record != null && !record.matches(before)) throw ControlError(NoticeKind.CONFLICT)
        if (before == after) throw ControlError(localized(R.string.calls_no_changes, "Нет изменений."))
        transition(record?.original ?: before, before, after)
    }

    fun rollback(target: Settings): Boolean {
        val record = store.load() ?: throw ControlError(localized(R.string.calls_no_saved_call_settings, "Нет сохранённых настроек звонков."))
        if (target != record.original) throw ControlError(localized(R.string.calls_settings_changed_refresh_sim_status, "Настройки изменились. Обновите статус SIM."))
        val current = radio.read()
        if (current != target && !record.matches(current)) throw ControlError(NoticeKind.CONFLICT)
        transition(record.original, current, target)
        return current != target
    }

    fun reapply(availableVoice: Int): Boolean {
        val record = store.load() ?: throw ControlError(localized(R.string.calls_no_saved_call_settings, "Нет сохранённых настроек звонков."))
        if (record.pending != null) throw ControlError(localized(R.string.calls_check_previous_changes_in_sim_settings, "Проверьте предыдущие изменения в настройках SIM."))
        val live = radio.read()
        if (live == record.confirmed) return false
        if (live != record.original) throw ControlError(NoticeKind.CONFLICT)
        // Never enable an unavailable service during unattended recovery.
        val enabling = record.confirmed.bits and live.bits.inv()
        if (enabling and availableVoice != enabling)
            throw ControlError(localized(R.string.calls_selected_calls_unavailable_in_this_profile, "Профиль SIM не подтвердил доступность выбранных звонков. Настройки не изменены."))
        // Only a complete return to the known initial state is eligible.
        transition(record.original, live, record.confirmed)
        return true
    }

    private fun transition(original: Settings, before: Settings, target: Settings) {
        var current = before
        // When swapping voice paths, enable the new one before disabling the old one.
        while (current != target) {
            if (radio.read() != current) throw ControlError(NoticeKind.CONFLICT)
            val changeLte = current.volte != target.volte && (target.volte || current.vowifi == target.vowifi)
            val next = if (changeLte) current.copy(volte = target.volte) else current.copy(vowifi = target.vowifi)
            store.save(Record(original, current, next))
            radio.write(current, next)
            if (radio.read() != next) {
                throw ControlError(localized(R.string.calls_change_unconfirmed_refresh_sim_status_and, "Android не подтвердил изменение. Обновите статус SIM и проверьте звонки."))
            }
            store.save(Record(original, next))
            current = next
        }
        if (radio.read() != target) throw ControlError(NoticeKind.CONFLICT)
        if (target == original) store.save(null)
    }

    companion object {
        val CONFLICT get() = localized(R.string.calls_settings_changed_outside_the_app_changes, "Настройки изменились вне приложения. Запись остановлена. Сверьте значения с настройками Android.")
    }
}
