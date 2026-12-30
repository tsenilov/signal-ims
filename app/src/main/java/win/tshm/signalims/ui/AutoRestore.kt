package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.compose.LifecycleResumeEffect
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import win.tshm.signalims.control.BootPlan
import win.tshm.signalims.control.Identity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import win.tshm.signalims.control.ImsController
import win.tshm.signalims.control.LineState
import win.tshm.signalims.control.editBasis

// A missing readback does not mean that the user should write the profile again.
internal fun restoreHint(line: LineState): Int? {
    val ready =
        !line.profilePending && !line.profileMissing && line.profileError == null && !line.pending && !line.conflict &&
        line.blocked == null && line.volte != null && line.vowifi != null
    return when {
        !ready -> R.string.restore_check_sim_status
        line.restore == null && line.profileCode == 0 -> R.string.restore_available_after_settings_are_applied_to
        else -> null
    }
}

@Composable
internal fun AutoRestore(sim: SimSummary, line: LineState, busy: Boolean, controller: ImsController) {
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Notification delivery is optional and never controls whether settings are restored.
    }
    val hint = restoreHint(line)
    val canEnable = hint == null
    val canChange = !busy && (line.autoRestore || canEnable)
    var confirming by remember(sim, line.editBasis(), busy) { mutableStateOf(false) }
    SettingRow(
        name = localized(R.string.restore_apply_automatically, "Применять автоматически"),
        description = when {
            line.autoRestore -> localized(R.string.restore_via_wi_fi_and_wireless_debugging, "Через Wi-Fi и беспроводную отладку")
            hint == R.string.restore_check_sim_status -> localized(hint, "Автоприменение пока недоступно. Проверьте состояние SIM.")
            hint != null -> localized(hint, "Сначала примените настройки для этой SIM")
            else -> localized(R.string.restore_via_wi_fi_and_wireless_debugging, "Через Wi-Fi и беспроводную отладку")
        },
        checked = line.autoRestore,
        enabled = canChange,
        help = { AUTO_HELP },
        onToggle = { confirming = true },
    )
    if (!confirming || !canChange) return
    val enable = !line.autoRestore
    AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(if (enable) localized(R.string.restore_enable_automatic_restore, "Включить восстановление?") else localized(R.string.restore_disable_automatic_restore, "Отключить восстановление?")) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("${sim.name}\n${sim.location}", style = MaterialTheme.typography.titleMedium)
                if (enable) {
                    Text(localized(R.string.restore_after_a_restart_signal_ims_can, "После перезагрузки signal-ims сможет повторно применить выбранные настройки без нового подтверждения."))
                    Text(
                        "VoLTE — ${status(line.volte == true)} · VoWiFi — ${status(line.vowifi == true)}",
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(localized(R.string.restore_android_may_restore_the_profile_itself, "Android может загрузить сохранённый профиль сам. Для повторной записи через signal-ims нужны прежняя SIM и беспроводная отладка."))
                    Text(localized(R.string.restore_reapplying_may_interrupt_service_restoring_carrier, "Повторное применение может временно прервать связь. Возврат к настройкам оператора отключит автоприменение."))
                    Text(localized(R.string.restore_notifications_are_recommended_but_optional, "Рекомендуем разрешить уведомления. Отказ не помешает включить восстановление."))
                } else {
                    Text(localized(R.string.restore_after_a_restart_signal_ims_will, "После перезагрузки приложение больше не будет применять настройки этой SIM. Действующий профиль можно снять в настройках приложения."))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val live = controller.state.value
                if (confirming && live.connected && !live.busy && live.lines[sim.subId]?.editBasis() == line.editBasis()) {
                    confirming = false
                    controller.setAutoRestore(sim.subId, sim.slot, enable)
                    if (enable && Build.VERSION.SDK_INT >= 33 &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                } else {
                    confirming = false
                }
            }) { Text(if (enable) localized(R.string.restore_enable, "Включить") else localized(R.string.restore_disable, "Отключить")) }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(localized(R.string.restore_cancel, "Отмена")) } },
    )
}

@Composable
internal fun LastRestore(id: Identity) {
    val context = LocalContext.current
    val plan = remember(context) { BootPlan(context.applicationContext) }
    val stream = remember(plan, id) { plan.results(id) }
    // Include the saved result in the very first layout after returning.
    val initial = remember(plan, id) { plan.lastFor(id) }
    val result by stream.collectAsStateWithLifecycle(initialValue = initial)
    val latest = result ?: return
    val date = java.util.Date(latest.at)
    val stamp = android.text.format.DateFormat.getDateFormat(context).format(date) +
        " · " + android.text.format.DateFormat.getTimeFormat(context).format(date)
    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider()
        Text(localized(R.string.restore_result, "Последнее автоприменение") + " · " + stamp,
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(latest.notice.render(), style = MaterialTheme.typography.bodyMedium)
    }
}

// Covers both quick apply and explicit enrollment. The result remains available
// locally even when the owner chooses to keep notifications disabled.
@Composable
internal fun RestoreNotifications() {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) } ?: return
    var blocked by remember(context) { mutableStateOf(false) }
    var channel by remember(context) { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        channel = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel("ims_boot")?.importance == NotificationManager.IMPORTANCE_NONE
        blocked = channel || !manager.areNotificationsEnabled()
        onPauseOrDispose { }
    }
    if (!blocked) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        Text(localized(R.string.restore_silent, "Уведомления отключены. Результат восстановления появится здесь."),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = {
            val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            if (channel) {
                val specific = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, "ims_boot")
                context.openSettings(specific, app)
            } else context.openSettings(app)
        }) { Text(localized(R.string.update_enable_notifications, "Включить уведомления")) }
    }
}
