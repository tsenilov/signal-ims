package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import win.tshm.signalims.localized
import java.util.Locale

internal fun BootEvent.elapsedLabel(locale: Locale): String {
    val ms = delayMs ?: return "—"
    val seconds = String.format(locale, "%.1f", ms / 1000.0)
    return localized(R.string.history_duration, "$seconds с", seconds)
}

// This is an interval between observations on the same SIM, not an
// estimate of when registration happened. Keep WorkManager backoff separate.
internal fun BootEvent.intervalLabel(previous: BootEvent?, locale: Locale): String? {
    if (previous == null || attempt != previous.attempt || state == BootState.STARTED) return null
    val start = previous.delayMs ?: return null
    val end = delayMs ?: return null
    // Omit simultaneous observations and intervals that would round to +0.0.
    if (end - start < 50L) return null
    val seconds = String.format(locale, "%+.1f", (end - start) / 1000.0)
    return localized(R.string.history_duration, "$seconds с", seconds)
}

// Only VOICE_READY records when the app first confirmed voice availability.
// The network may have registered the line earlier.
internal fun BootEvent.traceLabel(history: List<BootEvent> = emptyList()): String {
    // Older workers recorded normal discovery as WAITING.
    val displayState = if (state == BootState.WAITING && reason == NoticeKind.NEED_DEBUG)
        BootState.SEARCHING else state
    val stage = when (displayState) {
        BootState.RECEIVED -> return localized(R.string.trace_received, "Получен сигнал о перезагрузке")
        BootState.STARTED -> return localized(R.string.trace_attempt, "Попытка $attempt", attempt)
        BootState.SEARCHING -> return localized(R.string.trace_search, "Поиск беспроводной отладки")
        BootState.WRITTEN -> return localized(R.string.trace_written, "Настройки применены")
        BootState.SETTLING -> return localized(R.string.trace_settling, "Стабилизация модема")
        BootState.IMS_UNKNOWN -> return atBootCheck(localized(R.string.boot_ims_unknown, "IMS · Нет данных"))
        BootState.UNREGISTERED -> return atBootCheck(localized(R.string.ims_ims_not_registered, "IMS · Нет регистрации"))
        BootState.VOICE_UNCONFIRMED -> return atBootCheck(localized(R.string.ims_ims_registered_voice_unconfirmed,
            "IMS · Есть регистрация. Звонки не подтверждены"))
        BootState.VOICE_READY -> return atBootCheck(localized(R.string.trace_voice_ready, "Голос через IMS подтверждён"))
        BootState.CHECKED -> return localized(R.string.trace_verified, "Настройки проверены")
        BootState.WAITING -> localized(R.string.trace_waiting, "Ожидание")
        BootState.RETRY -> localized(R.string.trace_retry, "Запланирован повтор")
        BootState.FINISHED -> localized(R.string.trace_done, "Завершено")
    }
    val detail = when (val kind = reason) {
        null -> return stage
        NoticeKind.NEED_WIFI -> localized(R.string.trace_wifi, "Нет подключения к Wi-Fi")
        NoticeKind.NEED_DEBUG -> localized(R.string.trace_debug, "Беспроводная отладка недоступна")
        NoticeKind.NO_ADB -> localized(R.string.trace_adb, "Нет связи с локальным ADB")
        NoticeKind.IN_CALL -> localized(R.string.trace_call, "Идёт звонок")
        NoticeKind.LOADING -> localized(R.string.trace_loading, "Профиль SIM ещё загружается")
        NoticeKind.NO_SIM, NoticeKind.MISSING_SIM -> localized(R.string.trace_sim, "SIM недоступна")
        NoticeKind.CHECK_SETTINGS -> if (state == BootState.FINISHED) Notice(kind).render()
            else localized(R.string.trace_update, "Ожидается установка обновления")
        // Older traces folded successful readback into the final result.
        NoticeKind.RESTORED -> {
            if (history.any { it.attempt == attempt && it.state == BootState.CHECKED }) return stage
            return localized(R.string.trace_verified, "Настройки проверены")
        }
        NoticeKind.CURRENT -> return localized(R.string.boot_settings_already_applied, "Настройки уже действовали")
        NoticeKind.SYSTEM_RESTORED -> return Notice(kind).render()
        NoticeKind.MISMATCH -> localized(R.string.trace_mismatch, "Настройки звонков не совпадают")
        NoticeKind.READBACK_MISSING -> localized(R.string.trace_readback, "Не удалось проверить настройки звонков")
        else -> Notice(kind).render()
    }
    return "$stage · $detail"
}

internal fun List<BootEvent>.latestAttemptIndex(): Int {
    val latest = lastOrNull()?.attempt ?: return 0
    return if (any { it.attempt in 1 until latest }) indexOfFirst { it.attempt == latest } else 0
}

@Composable
internal fun RestoreHistory(id: Identity) {
    val app = LocalContext.current.applicationContext
    val stream = remember(app, id) { BootTrace(app).events(id) }
    val events by stream.collectAsStateWithLifecycle(initialValue = emptyList())
    if (events.isEmpty()) return
    val locale = LocalConfiguration.current.locales[0]
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var expanded by remember(id) { mutableStateOf(false) }
    val latest = events.latestAttemptIndex()
    SettingsGroup(stringResource(R.string.trace_title)) {
        Text(stringResource(R.string.trace_clock), Modifier.padding(bottom = 6.dp).testTag("restoreClock"),
            style = type.bodySmall, color = colors.onSurfaceVariant)
        val rows = if (expanded) events else events.drop(latest)
        rows.forEachIndexed { index, event ->
            val start = event.state == BootState.STARTED
            if (start && index > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(event.elapsedLabel(locale), style = type.labelLarge, color = colors.primary)
                    event.intervalLabel(rows.getOrNull(index - 1), locale)?.let { interval ->
                        Text(interval, style = type.labelMedium, color = colors.onSurfaceVariant)
                    }
                }
                Text(event.traceLabel(rows), Modifier.weight(2.5f),
                    style = if (start) type.titleSmall else type.bodyMedium)
            }
        }
        if (latest > 0) TextButton(onClick = { expanded = !expanded },
            modifier = Modifier.testTag("restoreAttempts")) {
            Text(stringResource(if (expanded) R.string.trace_less else R.string.trace_all))
        }
    }
}
