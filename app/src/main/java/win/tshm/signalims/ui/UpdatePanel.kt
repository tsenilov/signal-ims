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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.Job
import win.tshm.signalims.updates.UpdateState
import win.tshm.signalims.updates.UpdateTrigger
import win.tshm.signalims.updates.checkOnOpen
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
internal fun UpdatePanel(about: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by Updater.state.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var permitted by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
    fun notificationsEnabled() = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    var notices by remember { mutableStateOf(notificationsEnabled()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notices = it }
    var task by remember { mutableStateOf<Job?>(null) }
    LifecycleResumeEffect(context) {
        notices = notificationsEnabled()
        permitted = context.packageManager.canRequestPackageInstalls()
        val reconciliation = scope.launch { Updater.reconcile(context) }
        val detach = Updater.attach { context.openSettings(it) }
        onPauseOrDispose {
            detach()
            reconciliation.cancel()
            // Never queue an installation for a later visit to the app.
            task?.cancel()
        }
    }
    val ready = state.ready
    val installing = state.session != null
    val preparing = task != null && !installing
    val idle = !installing && !state.busy && !preparing
    fun install() {
        if (ready == null || !idle || !permitted || task != null) return
        expanded = true
        val requestJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            Updater.install(context, ready)
        }
        task = requestJob
        requestJob.invokeOnCompletion { if (task === requestJob) task = null }
        requestJob.start()
    }
    fun details() {
        expanded = true
        if (installing) {
            scope.launch { Updater.reconcile(context) }
        } else if (state.checkOnOpen(System.currentTimeMillis())) {
            scope.launch { Updater.check(context, UpdateTrigger.PANEL) }
        }
    }
    fun close() {
        task?.cancel()
        expanded = false
    }
    UpdateHeader(state, permitted, ::install, ::details, about)
    if (!expanded) return
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(localized(R.string.update_updates, "Обновления")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(androidx.compose.ui.res.stringResource(R.string.version_installed, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.titleMedium)
                if (ready != null && !installing && !state.busy) {
                    Text(androidx.compose.ui.res.stringResource(R.string.version_downloaded, ready.version),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                }
                if (!idle && !state.recovered) {
                    val progress = state.progress
                    if (progress != null) {
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text(localized(R.string.update_downloaded_1, "Загружено $progress%", progress))
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.message?.takeUnless { ready != null && idle &&
                    it == localized(R.string.installer_file_and_signature_verified, "Файл и подпись проверены") }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                if (ready != null && idle && !permitted) {
                    Text(localized(R.string.update_allow_installs_from_signal_ims_in, "Разрешите установку из signal-ims в настройках Android."))
                    Button(onClick = { Updater.permission(context) },modifier = Modifier.fillMaxWidth()) {
                        Text(localized(R.string.update_open_permission_settings, "Открыть разрешение"))
                    }
                } else if (ready != null && idle) {
                    Button(onClick = ::install, modifier = Modifier.fillMaxWidth()) {
                        Text(localized(R.string.update_install_1, "Обновить до ${ready.version}", ready.version))
                    }
                }
                if (installing && state.recovered) {
                    OutlinedButton(onClick = { scope.launch { Updater.reconcile(context) } },
                        modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.refresh, "Обновить")) }
                    TextButton(onClick = {
                        state.session?.let { id -> scope.launch { Updater.reconcile(context, cancelId = id) } }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(localized(R.string.update_cancel_install, "Отменить установку"), color = MaterialTheme.colorScheme.error)
                    }
                }
                if (preparing || installing) return@Column
                if (ready == null && idle) {
                    Text(androidx.compose.ui.res.stringResource(R.string.update_manual_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = { scope.launch { Updater.check(context, UpdateTrigger.MANUAL) } },
                        modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.update_check_now, "Проверить сейчас")) }
                }
                TextButton(onClick = {
                    val tag = ready?.version ?: BuildConfig.VERSION_NAME
                    val page = win.tshm.signalims.updates.releasePage(tag)
                    context.openSettings(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(page)))
                }) { Text(localized(R.string.update_release_notes, "Что нового")) }
                HorizontalDivider()
                SettingRow(localized(R.string.update_download_over_wi_fi, "Автозагрузка по Wi-Fi"),localized(R.string.update_github_source, "Установка после подтверждения"),
                    state.automatic, idle, inset = false, help = {
                        localized(R.string.update_auto_info, "Автозагрузка только по Wi-Fi без тарификации. Вручную можно скачать и по мобильной сети.")
                    }) { Updater.preferences(context,it) }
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
                val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                if (state.failure != null && state.attempted > 0) {
                    Text(localized(R.string.update_attempt, "Последняя попытка") + " · " +
                        format.format(Date(state.attempted)), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                if (state.last > 0) Text("GitHub Releases · " + localized(R.string.update_success, "Успешная проверка") + " · " +
                    format.format(Date(state.last)), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = ::close) {
                Text(if (preparing) localized(R.string.pair_cancel, "Отменить") else localized(R.string.editor_close, "Закрыть"))
            }
        },
    )
}

@Composable
internal fun UpdateHeader(
    state: UpdateState,
    permitted: Boolean,
    install: () -> Unit,
    details: () -> Unit,
    about: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val ready = state.ready
    val available = ready != null && state.session == null && !state.busy
    val label = when {
        state.session != null && state.recovered -> localized(R.string.update_update, "Обновление")
        state.session != null -> localized(R.string.update_installing, "Установка…")
        state.progress != null -> "${state.progress}%"
        available && permitted -> localized(R.string.update_install_1, "Обновить до ${ready.version}", ready.version)
        ready != null -> localized(R.string.update_update, "Обновление")
        else -> null
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val below = label != null && (maxWidth.value / LocalDensity.current.fontScale < 375f || label.length > 21)
        @Composable fun action(modifier: Modifier) {
            if (label == null) return
            if (available) {
                FilledTonalButton(onClick = if (permitted) install else details,
                    modifier = modifier.testTag("updateReady"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text(label) }
            } else {
                TextButton(onClick = details, modifier = modifier) { Text(label) }
            }
        }
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BrandMark(28.dp)
                Text("signal-ims", modifier = Modifier.weight(1f).padding(start = 10.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                if (!below) action(Modifier)
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, localized(R.string.update_app_menu, "Меню приложения")) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(localized(R.string.update_updates, "Обновления")) }, onClick = { menu = false; details() })
                        DropdownMenuItem(text = { Text(localized(R.string.update_about, "О приложении")) }, onClick = { menu = false; about() })
                    }
                }
            }
            if (below) action(Modifier.fillMaxWidth().padding(horizontal = 18.dp))
        }
    }
}
