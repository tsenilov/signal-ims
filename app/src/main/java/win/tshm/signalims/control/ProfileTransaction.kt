package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.util.UUID

// 0.5.1 stored this exact text in per-SIM diagnostic preferences.
internal const val WRITE_DENIED_MESSAGE = "Android запретил запись профиля через ADB. Повторное сопряжение не поможет. Проверьте доступность услуг в разделе «Действующий профиль Android»."

// Keep the journal. Only the old direct-ADB denial belongs to the retired writer.
internal fun visibleFailure(message: String?, api: Int) =
    message.takeUnless { api >= 34 && it == WRITE_DENIED_MESSAGE }

internal class ExternalProfile : ControlError(localized(R.string.change_profile_changed_outside_signal_ims_settings, "Профиль изменён вне signal-ims. Настройки доступны только для чтения."))

internal data class Check(val plan: Plan?, val base: String? = null, val effective: Boolean = true) {
    init { require(if (plan == null) base != null && hashPattern.matches(base) else base == null) }
    companion object {
        fun parse(output: String): Check {
            val result = output.lineSequence().map { it.trim() }.filter { it.startsWith("PROFILE1 ") }
                .singleOrNull()?.removePrefix("PROFILE1 ")
            if (result == "WRITE_DENIED") throw ControlError(WRITE_DENIED_MESSAGE, NoticeKind.LEGACY_DENIED)
            if (result == "WRITE_UNSUPPORTED") throw ControlError(NoticeKind.UNSUPPORTED)
            if (result == "WRITE_REJECTED") throw ControlError(NoticeKind.REJECTED)
            if (result == "WRITE_ERROR") throw ControlError(NoticeKind.WRITE_ERROR)
            if (result == "UNCHANGED") throw ControlError(NoticeKind.UNCHANGED)
            if (result == "STALE") throw ControlError(NoticeKind.STALE)
            if (result == "DENIED") throw ControlError(localized(R.string.change_android_denied_carrierconfig_access_check_debugging, "Android отказал в доступе к CarrierConfig. Проверьте разрешения отладки."))
            if (result == "UNSUPPORTED") throw ControlError(localized(R.string.change_carrierconfig_has_changed_in_this_android, "Системный интерфейс CarrierConfig изменился на этой версии Android."))
            if (result == "LAYERS") throw ControlError(localized(R.string.change_cannot_read_carrierconfig_overrides_for_this, "Не удалось разобрать переопределения CarrierConfig для этого слота. Запись остановлена."))
            if (result == "FOREIGN") throw ExternalProfile()
            if (result == "MISMATCH") throw ControlError(NoticeKind.PARTIAL)
            if (result != null && result.startsWith("0 ") && hashPattern.matches(result.drop(2)))
                return Check(null, result.drop(2))
            val code = result?.removePrefix("INACTIVE ")
            if (code != null && Regex("-?[1-9][0-9]{0,4}").matches(code)) {
                val plan = runCatching { Plan.decode(code.toInt()) }.getOrNull()
                if (plan != null) return Check(plan, effective = result == code)
            }
            throw ControlError(localized(R.string.change_cannot_verify_android_profile_refresh_when, "Не удалось проверить профиль Android. Обновите данные после подключения SIM."))
        }
    }
}

internal interface CarrierPort {
    fun inspect(record: ProfileRecord?): Check
    fun install(record: ProfileRecord, plan: Plan)
    fun remove(record: ProfileRecord, plan: Plan)
    fun settings(): Settings
}

internal interface ProfileStore {
    fun load(): ProfileRecord?
    fun save(record: ProfileRecord?)
}

internal class ProfileTransaction(private val port: CarrierPort, private val store: ProfileStore) {
    fun apply(previous: Plan?, target: Plan, base: String, expected: Settings, original: Settings = expected) {
        val old = store.load()
        if (previous != old?.applied || old?.pending == true || target == previous ||
            (old != null && old.base != base)) throw ControlError(NoticeKind.STALE)
        val current = port.inspect(old)
        if (current != (previous?.let { Check(it) } ?: Check(null, base)) || port.settings() != expected)
            throw ControlError(NoticeKind.STALE)
        val intent = ProfileRecord(old?.token ?: UUID.randomUUID().toString().replace("-", ""),
            base, previous, target, true, old?.initial ?: original)
        store.save(intent)
        if (previous != null) clear(intent, previous)
        commit(intent, target)
    }

    // Only on a new explicit confirmation. A prior write may have had a lost response.
    // Recheck the exact clean baseline and the preferences before replacing its journal.
    fun resumeMissing(shown: ProfileRecord, target: Plan?, expected: Settings, savedCalls: Record? = null) {
        if (store.load() != shown || port.inspect(shown) != Check(null, shown.base) ||
            port.settings() != expected || store.load() != shown) throw ControlError(NoticeKind.STALE)
        if (target == null) {
            // Only discard the empty profile journal if either the baseline is live, or
            // the independent call journal still holds the exact original and confirmed pair.
            if (expected != shown.initial && savedCalls != Record(shown.initial, expected))
                throw ControlError(NoticeKind.STALE)
            store.save(null)
            return
        }
        val intent = shown.copy(applied = null, next = target, pending = true)
        store.save(intent)
        commit(intent, target)
    }

    // A previous attempt left no Android overlay. Only a new foreground Apply can
    // use today's switches as the starting point. Never roll back an outside edit.
    fun startClean(shown: ProfileRecord, target: Plan, expected: Settings, calls: Store) {
        if (target.persistent || calls.load() != null || store.load() != shown ||
            port.inspect(shown) != Check(null, shown.base) || port.settings() != expected ||
            calls.load() != null || store.load() != shown) throw ControlError(NoticeKind.STALE)
        val intent = ProfileRecord(UUID.randomUUID().toString().replace("-", ""),
            shown.base, null, target, true, expected)
        store.save(intent)
        commit(intent, target)
    }

    private fun clear(record: ProfileRecord, current: Plan) {
        port.remove(record, current)
        if (port.inspect(record) != Check(null, record.base)) throw ControlError(NoticeKind.STALE)
    }

    private fun commit(intent: ProfileRecord, target: Plan) {
        port.install(intent, target)
        if (port.inspect(intent) != Check(target)) throw ControlError(NoticeKind.STALE)
        store.save(intent.copy(applied = target, next = null, pending = false))
    }

    fun rollback(expected: ProfileRecord): Boolean {
        val record = store.load()
        if (record != expected) throw ControlError(NoticeKind.STALE)
        val current = port.inspect(record)
        if (current.plan != null) {
            if (current.plan != record.applied && current.plan != record.next) throw ControlError(NoticeKind.STALE)
            val removing = record.copy(applied = current.plan, next = null, pending = true)
            store.save(removing)
            clear(removing, current.plan)
        } else if (current.base != record.base) throw ControlError(NoticeKind.STALE)
        val unchanged = port.settings() == record.initial
        // Preserve the actual before-values if Android did not revert a user preference.
        if (unchanged) store.save(null)
        return unchanged
    }

    // Only reapply a confirmed, opted-in plan on a pristine copy of the exact former baseline.
    fun restore(sessionOptIn: Boolean = false): Boolean {
        val record = store.load() ?: throw ControlError(NoticeKind.STALE)
        val desired = record.applied
        if (record.pending || desired == null || (!desired.persistent && !sessionOptIn)) throw ControlError(NoticeKind.STALE)
        val current = port.inspect(record)
        if (current == Check(desired)) return false
        if (current != Check(null, record.base)) throw ControlError(NoticeKind.STALE)
        val intent = record.copy(applied = null, next = desired, pending = true)
        store.save(intent)
        commit(intent, desired)
        return true
    }

    companion object { val STALE get() = localized(R.string.change_profile_changed_refresh_sim_status, "Профиль изменился. Обновите статус SIM.") }
}
