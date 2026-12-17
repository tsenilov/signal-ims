package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

// Separate from the write queue by design. A successful read must demonstrate
// that the instrumented code shares this process and resolved this exact SIM.
internal class ProbeBridge {
    private class Ticket(val line: Identity, val key: String = UUID.randomUUID().toString())
    private val pending = AtomicReference<Ticket?>()

    fun run(line: Identity, invoke: (String) -> String): String {
        val ticket = Ticket(line)
        check(pending.compareAndSet(null, ticket))
        try {
            val reply = invoke(ticket.key)
            return probeReport(reply, pending.get() !== ticket)
        } finally {
            pending.compareAndSet(ticket, null)
        }
    }

    fun receive(key: String): Identity? {
        val ticket = pending.get() ?: return null
        if (key != ticket.key || !pending.compareAndSet(ticket, null)) return null
        return ticket.line
    }
}

internal val probeBridge = ProbeBridge()

internal fun supportCommand(nonce: String): String {
    require(UUID.fromString(nonce).toString() == nonce)
    return "am instrument -w --no-restart -e check read -e probe $nonce win.tshm.signalims/.control.ProfileInstrumentation"
}

internal fun probeReport(output: String, received: Boolean): String {
    val lines = output.lineSequence().map { it.trim() }.toList()
    val reply = lines.singleOrNull { it.startsWith("INSTRUMENTATION_RESULT: signal=") }?.substringAfter('=')
    val success = lines.filter { it.startsWith("INSTRUMENTATION_CODE:") } == listOf("INSTRUMENTATION_CODE: -1")
    if (!success || lines.any { it.startsWith("INSTRUMENTATION_FAILED") ||
        it.startsWith("INSTRUMENTATION_ABORTED") || it.contains("shortMsg=") })
        return localized(R.string.probe_android_check_failed_profile_unchanged, "Не удалось выполнить проверку Android. Профиль не менялся.")
    if (!received || reply == "PROBE_PROCESS") return localized(R.string.probe_cannot_reach_signal_ims_profile_unchanged, "Нет связи с процессом signal-ims. Профиль не менялся.")
    if (reply == "PROBE_AMBIGUOUS") return localized(R.string.probe_sim_changed_during_the_check_refresh, "SIM изменилась во время проверки. Обновите список.")
    if (reply == "PROBE_WAIT") return localized(R.string.probe_sim_profile_still_loading_try_again, "Профиль SIM ещё не загружен. Проверьте позже.")
    if (reply == "PROBE_LAYERS") return localized(R.string.probe_cannot_verify_profile_source_changes_paused, "Не удалось проверить источник профиля. Запись приостановлена.")
    val match = Regex("PROBE_([023])_([0-3])_(CLEAN|OCCUPIED)").matchEntire(reply.orEmpty())
        ?: return localized(R.string.probe_android_check_unconfirmed_profile_unchanged, "Android не подтвердил результат проверки. Профиль не менялся.")
    val method = when (match.groupValues[1]) {
        "0" -> localized(R.string.probe_this_android_version_lacks_the_required, "В этой версии Android метод записи недоступен.")
        else -> localized(R.string.probe_method_available_write_permission_has_not, "Метод доступен. Право на запись не проверялось.")
    }
    val overlay = if (match.groupValues[3] == "OCCUPIED") localized(R.string.probe_profile_contains_changes, "В профиле есть изменения.") else localized(R.string.probe_carrier_defaults_are_active, "Действует профиль оператора.")
    return localized(R.string.probe_connected_to_the_app_and_sim, "Связь с приложением и SIM подтверждена. $method $overlay", method, overlay)
}
