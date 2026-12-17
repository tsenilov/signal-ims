package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import win.tshm.signalims.BuildConfig
import win.tshm.signalims.updates.Updater
import java.text.DateFormat
import java.util.Date

@Composable
internal fun UpdatePanel(radioBusy: Boolean, about: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by Updater.state.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var permitted by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
    fun notificationsEnabled() = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    var notices by remember { mutableStateOf(notificationsEnabled()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notices = it }
    val confirmation = state.confirmation
    LifecycleResumeEffect(confirmation) {
        notices = notificationsEnabled()
        permitted = context.packageManager.canRequestPackageInstalls()
        if (confirmation != null && Updater.takeConfirmation(confirmation)) {
            if (!context.openSettings(confirmation)) {
                Updater.report(localized(R.string.update_open_the_android_notification_to_finish, "Откройте уведомление Android для завершения установки."))
            }
        }
        onPauseOrDispose { }
    }
    val ready = state.ready
    val installing = state.session != null
    val idle = !installing && !state.busy
    val canInstall = idle && permitted && !radioBusy
    fun install() {
        if (ready != null && canInstall) scope.launch { Updater.install(context, ready) }
    }
    if (ready != null && canInstall) {
        FilledTonalButton(onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 14.dp)) { Text(localized(R.string.update_update, "Обновление")) }
    } else if (ready != null || installing || state.progress != null) {
        TextButton(onClick = { expanded = true }) {
            Text(when {
                installing -> localized(R.string.update_installing, "Установка…")
                state.progress != null -> "${state.progress}%"
                else -> localized(R.string.update_update, "Обновление")
            })
        }
    }
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, localized(R.string.update_app_menu, "Меню приложения")) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(localized(R.string.update_updates, "Обновления")) }, onClick = { menu = false; expanded = true })
            DropdownMenuItem(text = { Text(localized(R.string.update_about, "О приложении")) }, onClick = { menu = false; about() })
        }
    }
    if (!expanded) return
    AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text(localized(R.string.update_updates, "Обновления")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("signal-ims · ${BuildConfig.VERSION_NAME} · GitHub Releases", style = MaterialTheme.typography.titleMedium)
                if (ready != null && !installing) {
                    Text(localized(R.string.update_new_version_1, "Новая версия · ${ready.version}", ready.version), color = MaterialTheme.colorScheme.primary)
                }
                if (!idle) {
                    val progress = state.progress
                    if (progress != null) {
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text(localized(R.string.update_downloaded_1, "Загружено $progress%", progress))
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.message?.let { Text(it,style = MaterialTheme.typography.bodyMedium) }
                if (ready != null && idle && !permitted) {
                    Text(localized(R.string.update_allow_installs_from_signal_ims_in, "Разрешите установку из signal-ims в настройках Android."))
                    Button(onClick = { Updater.permission(context) },modifier = Modifier.fillMaxWidth()) {
                        Text(localized(R.string.update_open_permission_settings, "Открыть разрешение"))
                    }
                } else if (ready != null && idle) {
                    Button(onClick = { install() }, enabled = canInstall, modifier = Modifier.fillMaxWidth()) {
                        Text(localized(R.string.update_install_1, "Установить ${ready.version}", ready.version))
                    }
                }
                if (radioBusy && ready != null) Text(localized(R.string.update_wait_for_the_sim_operation_to, "Дождитесь завершения операции с SIM."))
                TextButton(onClick = {
                    val tag = ready?.version ?: BuildConfig.VERSION_NAME
                    val page = win.tshm.signalims.updates.releasePage(tag)
                    context.openSettings(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(page)))
                }) { Text(localized(R.string.update_release_notes, "Что нового")) }
                HorizontalDivider()
                SettingRow(localized(R.string.update_download_over_wi_fi, "Автозагрузка по Wi-Fi"),localized(R.string.update_github_source, "Установка после подтверждения"),
                    state.automatic, idle, inset = false) { Updater.preferences(context,it) }
                if (state.automatic) {
                    FlowRow(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        win.tshm.signalims.updates.checkHours.forEach { hours ->
                            FilterChip(selected = state.hours == hours, enabled = idle,
                                onClick = { Updater.preferences(context, true, hours) },
                                label = { Text(localized(R.string.update_hours, "$hours ч", hours)) })
                        }
                    }
                }
                if (!notices && state.automatic && Build.VERSION.SDK_INT >= 33) {
                    TextButton(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text(localized(R.string.update_enable_notifications, "Включить уведомления"))
                    }
                }
                OutlinedButton(onClick = { scope.launch { Updater.check(context, true) } },
                    enabled = idle, modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.update_check_now, "Проверить сейчас")) }
                val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                if (state.failure != null && state.attempted > 0) {
                    Text(localized(R.string.update_attempt, "Последняя попытка") + " · " +
                        format.format(Date(state.attempted)), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                if (state.last > 0) Text(localized(R.string.update_success, "Успешная проверка") + " · " +
                    format.format(Date(state.last)), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text(localized(R.string.editor_close, "Закрыть")) } },
    )
}
