package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import win.tshm.signalims.localized

private val title get() = localized(R.string.self_check, "Самодиагностика")

@Composable
internal fun DiagnoseButton(enabled: Boolean, run: () -> Unit) {
    FilledTonalButton(onClick = run, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("diagnose")) {
        Text(title)
    }
}

internal fun Diagnosis.advice(): String? = when {
    paused -> localized(R.string.restore_paused, "Автоприменение приостановлено. Проверьте профиль и включите его снова в разделе «После перезагрузки».")
    issue == DiagnosticIssue.BUSY -> localized(R.string.update_wait_for_the_sim_operation_to, "Дождитесь завершения операции с SIM.")
    issue == DiagnosticIssue.ACCESS -> localized(R.string.device_wireless_debugging_access_unconfirmed, "Беспроводная отладка не подтвердила доступ.")
    issue == DiagnosticIssue.PROFILE -> localized(R.string.probe_sim_profile_still_loading_try_again, "Профиль SIM ещё не загружен. Проверьте позже.")
    issue == DiagnosticIssue.SWITCHES -> localized(R.string.device_could_not_read_both_settings, "Не удалось прочитать обе настройки.")
    issue == DiagnosticIssue.OFFLINE || allowed == null || volte == null || vowifi == null ->
        localized(R.string.diagnose_partial, "Для полной проверки подключите Wi-Fi и беспроводную отладку.")
    voice != null && voice.confirmedVoice != 0 -> null
    allowed == 0 -> localized(R.string.diagnose_profile, "Выберите нужные услуги в профиле SIM и нажмите «Применить».")
    allowed and Settings(volte, vowifi).bits == 0 ->
        localized(R.string.diagnose_calls, "Включите звонки по 4G или Wi-Fi в настройках SIM в Android.")
    voice?.registered == false -> localized(R.string.no_voice_contact, "Уточните у оператора, подключены ли VoLTE и VoWiFi для этого номера и SIM.")
    else -> localized(R.string.diagnose_wait, "Подождите минуту и проверьте снова. Если голоса всё ещё нет, уточните доступность услуги у оператора.")
}

// Reuse the validated foreground sample. Do not copy draft settings, infer
// voice from Wi-Fi or launch a full diagnostic read on each IMS callback.
internal fun Diagnosis.withVoice(id: Identity, line: LineState?): Diagnosis {
    if (line == null || line.slot != id.slot || line.voiceOrder < order) return this
    // A framework event first hides the old route. Its verified reading arrives
    // with the same sequence number and may fill that gap exactly once.
    if (line.voiceOrder == order && (order <= 0L || voice?.registered != null || line.registered == null))
        return this
    return copy(previousOnly = line.previousOnly, voice = line.voiceSnapshot(), at = line.checkedAt ?: at, order = line.voiceOrder,
        offlineEventOrder = if (issue == DiagnosticIssue.OFFLINE && line.offlineLive) line.voiceOrder else 0L,
        network = if (line.registered == false && issue == null)
            line.findings.forCalls((allowed ?: 0) and Settings(volte == true, vowifi == true).bits)
            else NetworkFindings())
}

@Composable
internal fun DiagnosisPage(name: String, id: Identity, controller: ImsController, online: Boolean,
                          line: LineState?, nr: NrPolicy = NrPolicy.Unknown, isYandex: Boolean = false, sim: SimSummary? = null, back: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    var attempt by remember(id, online, owner) { mutableIntStateOf(0) }
    // Retain a previous read only within this SIM and network. A handover
    // transitions through offline/checking and discards the previous route.
    var result by remember(id, online, owner) {
        mutableStateOf(if (online) controller.cachedDiagnosis(id) else null)
    }
    var loading by remember(id, online, owner, attempt) { mutableStateOf(attempt > 0 || result == null) }
    LaunchedEffect(owner, id, online, attempt) {
        // Refresh is an explicit one-shot request. Resuming the screen later
        // must never replay it or show readings for a previously selected SIM.
        var force = attempt > 0
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val allowRecent = !force
            force = false
            if (allowRecent) result = if (online) controller.cachedDiagnosis(id) else null
            loading = !allowRecent || result == null
            if (loading) {
                result = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                    controller.diagnose(id, online, allowRecent = allowRecent)
                }
                loading = false
            }
        }
    }
    // A vendor shell may be blocked in socket I/O beyond the coroutine deadline.
    var expired by remember(id, online, attempt, loading) { mutableStateOf(false) }
    LaunchedEffect(id, online, attempt, loading) {
        if (loading) {
            kotlinx.coroutines.delay(12_000)
            expired = true
        }
    }
    LaunchedEffect(id, line?.voiceOrder, line?.registered, loading) {
        if (!loading) result = result?.withVoice(id, line)
    }
    val event by ImsEvents.latest.collectAsStateWithLifecycle()
    val shown = if (expired) null else result?.withVoice(id, line)?.withServices(id, event)
    DiagnosisScreen(name, loading && !expired, shown, back, nr, isYandex, id.subId, sim) { attempt++ }
}

@Composable
internal fun DiagnosisScreen(name: String, loading: Boolean, result: Diagnosis?,
                             back: () -> Unit, nr: NrPolicy = NrPolicy.Unknown, isYandex: Boolean = false,
                             subId: Int = -1, sim: SimSummary? = null, refresh: () -> Unit) {
    val again = localized(R.string.diagnosis_refresh, "Проверить заново")
    val checking = localized(R.string.voice_checking_registration, "Проверяем регистрацию…")
    @Composable fun check() {
        TextButton(onClick = refresh, enabled = !loading,
            modifier = Modifier.testTag("repeatCheck").semantics {
                if (loading) stateDescription = checking
            }) {
            if (loading) CircularProgressIndicator(Modifier.size(18.dp).testTag("checkingDiagnosis"),
                strokeWidth = 2.dp)
            else Icon(Icons.Rounded.Refresh, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(again)
        }
    }
    // Keep both the title and action readable at large font sizes and in
    // languages where these labels cannot share one line.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val measure = androidx.compose.ui.text.rememberTextMeasurer()
        val type = MaterialTheme.typography
        val inline = with(androidx.compose.ui.platform.LocalDensity.current) {
            val heading = if (fontScale > 1.15f) type.titleMedium else type.titleLarge
            val labels = measure.measure(title, heading, softWrap = false).size.width +
                measure.measure(again, type.labelLarge, softWrap = false).size.width
            // Page padding, back button, gap, action padding, icon and spacer.
            labels + (16 + 48 + 12 + 32 + 20 + 6).dp.roundToPx() <= constraints.maxWidth
        }
        DetailPage(title, back, action = { if (inline) check() }) {
            if (!inline) Box(Modifier.align(Alignment.End)) { check() }
            if (loading && result == null) Text(checking, Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
            })
            if (result != null) DiagnosisResults(name, result, nr, loading, isYandex, subId, sim)
            else if (!loading) Text(localized(R.string.device_android_could_not_query_ims_refresh,
                "Android не выполнил запрос IMS. Обновите состояние."))
        }
    }
}

@Composable
private fun DiagnosisResults(name: String, report: Diagnosis, nr: NrPolicy, loading: Boolean, isYandex: Boolean, subId: Int, sim: SimSummary?) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val unknown = localized(R.string.editor_unknown, "Нет данных")
    val active = report.voice?.technologies.orEmpty()
    val historical = report.previousOnly
    val neutral = historical || active.isEmpty()
    val registered = report.voice?.registered
    val status = when (registered) {
        true -> localized(R.string.voice_ims_registered, "IMS зарегистрирован")
        false -> localized(R.string.voice_ims_not_registered, "Нет регистрации IMS")
        null -> localized(R.string.boot_ims_unknown, "IMS · Нет данных")
    }
    Surface(Modifier.fillMaxWidth().testTag("diagnosisResult"), shape = RoundedCornerShape(24.dp),
        color = if (neutral) c.surfaceContainerHigh else c.primaryContainer,
        contentColor = if (neutral) c.onSurface else c.onPrimaryContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (historical) Text(localized(R.string.update_last_check, "Последняя проверка").trimEnd(), style = t.labelLarge)
            CheckTime(report.at, name)
            Text(active.ifEmpty { status }, Modifier.semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            }, style = t.headlineSmall)
            if (registered == true) Text(if (active.isEmpty())
                localized(R.string.voice_unconfirmed, "Голос не подтверждён") else status, style = t.bodyMedium)
            if (!historical && report.canContactCarrier()) {
                NetworkReasons(report.network)
                if (isYandex) {
                    val uri = LocalUriHandler.current
                    Text(localized(R.string.yandex_note, "См. условия Яндекс Сим, п. 5.1.2."), style = t.bodyMedium)
                    TextButton(onClick = {
                        runCatching { uri.openUri("https://yandex.ru/legal/sim_generalterms/ru/") }
                    }, modifier = Modifier.testTag("yandexTerms")) {
                        Text(localized(R.string.yandex_terms, "Условия Яндекс Сим"))
                    }
                } else report.advice()?.let { Text(it, style = t.bodyMedium) }
                val context = LocalContext.current
                var copied by remember(report) { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(2400); copied = false } }
                FilledTonalButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    val clip = ClipData.newPlainText("signal-ims", report.supportText())
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    copied = runCatching { requireNotNull(clipboard).setPrimaryClip(clip) }.isSuccess
                }, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("copySupport")) {
                    Text(if (copied) localized(R.string.copied_ims, "Скопировано")
                        else localized(R.string.copy_ims, "Скопировать обращение оператору"),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            } else if (!historical) report.advice()?.let { Text(it, style = t.bodyMedium) }
        }
    }
    fun flag(value: Boolean?) = when (value) {
        true -> localized(R.string.policy_on, "Вкл.")
        false -> localized(R.string.policy_off, "Выкл.")
        null -> unknown
    }
    @Composable fun item(label: String, value: String, help: String) {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1.5f), style = t.bodyLarge)
            Text(value, Modifier.weight(1f), style = t.titleSmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                color = if (value == unknown) c.onSurfaceVariant else c.primary)
            HelpButton(label, help)
        }
    }
    if (sim != null) directoryDefault(sim.operator)?.let { entry ->
        SettingsGroup(localized(R.string.directory_title, "Справочник операторов") + " · " + sim.name) {
            OfferSummary(entry)
            if (entry.note in listOf(R.string.offer_moscow, R.string.offer_beeline, R.string.offer_abroad))
                Text(androidx.compose.ui.res.stringResource(requireNotNull(entry.note)), style = t.bodySmall)
            if (entry.url != null) CarrierDirectory(sim, details = true)
        }
    }
    SettingsGroup(localized(R.string.profile_sim, "Профиль SIM")) {
        item("VoLTE", flag(report.allowed?.let { it and 1 != 0 }), Option.LTE.explanation)
        HorizontalDivider(color = c.outlineVariant)
        item("VoWiFi", flag(report.allowed?.let { it and 2 != 0 }), Option.WIFI.explanation)
    }
    SettingsGroup(localized(R.string.editor_android_sim_settings, "Настройки SIM в Android")) {
        item("VoLTE", flag(report.volte), Option.LTE.explanation + "\n\n" + IMS_HELP)
        HorizontalDivider(color = c.outlineVariant)
        item("VoWiFi", flag(report.vowifi), Option.WIFI.explanation + "\n\n" + IMS_HELP)
    }
    if (subId >= 0) CallingPreference(subId, report.modes.home, report.modes.roaming)
    fun answer(value: Boolean?) = when (value) {
        true -> localized(R.string.cap_yes, "Да")
        false -> localized(R.string.cap_no, "Нет")
        null -> unknown
    }
    val measured = sampleTime(report.at)
    SettingsGroup(if (historical) "IMS · " + localized(R.string.update_last_check, "Последняя проверка").trimEnd() +
        " · " + measured else "IMS · " + measured) {
        if (registered == false) {
            Text(localized(R.string.cap_unregistered, "Нет регистрации IMS. Проверить SMS и видео сейчас нельзя."),
                style = t.bodyMedium)
        } else if (registered == null) {
            Text(localized(R.string.voice_unknown_status, "Статус неизвестен"), style = t.bodyMedium)
        } else {
            item("Cross-SIM", answer(report.services.crossSim), localized(R.string.cap_route,
                "Использует ли эта SIM мобильный интернет другой SIM для регистрации IMS."))
            HorizontalDivider(color = c.outlineVariant)
            item(localized(R.string.cap_video, "Видеозвонки (VT)"), answer(report.services.video),
                localized(R.string.cap_video_help, "Сообщает ли Android о доступности видеозвонков через IMS в текущей сети."))
            HorizontalDivider(color = c.outlineVariant)
            item(localized(R.string.cap_sms, "SMS через IMS"), answer(report.services.sms),
                localized(R.string.cap_sms_help, "Сообщает ли Android о доступности SMS через IMS. Доставка сообщений не проверяется."))
        }
    }
    NrPolicyGroup(report.nrMode ?: nr)
    SettingsGroup(localized(R.string.boot_after_restart, "После перезагрузки")) {
        item(localized(R.string.restore_apply_automatically, "Применять автоматически"), flag(report.restore), AUTO_HELP)
    }
}


// Keep the current registration separate from failures retained in Android’s history.
@Composable
private fun NetworkReasons(findings: NetworkFindings) {
    val t = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    if (!findings.any) {
        Text(localized(R.string.no_voice_reason, "Android не сообщил причину."), style = t.bodyMedium)
        return
    }
    val oldLte = staleFinding(findings.lteAt)
    val oldWifi = staleFinding(findings.wifiAt)
    if (findings.noLteVoice) {
        if (oldLte) {
            Text(localized(R.string.diagnosis_last_lte, "Последняя проверка VoLTE") +
                " · " + findingLabel(findings.lteAt, oldLte), style = t.labelMedium, color = c.onSurfaceVariant)
            Text(localized(R.string.diagnosis_lte_past, "Сеть не поддерживала VoLTE."), style = t.bodyMedium)
        } else Text(localized(R.string.no_voice_lte, "VoLTE недоступен в текущей сети."), style = t.bodyMedium)
    }
    if (findings.wifiUnknown) {
        val label = localized(R.string.diagnosis_last_wifi, "Последний отказ VoWiFi")
        val stamp = findingLabel(findings.wifiAt, oldWifi)
        Text(if (stamp.isBlank()) label else "$label · $stamp", style = t.labelMedium, color = c.onSurfaceVariant)
        Text(localized(R.string.no_voice_wifi, "При подключении VoWiFi сеть не распознала абонента."), style = t.bodyMedium)
    }
    var expanded by remember(findings) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("networkCodes")) {
        Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null)
        Spacer(Modifier.width(6.dp))
        Text(if (expanded) localized(R.string.diagnosis_hide_codes, "Скрыть коды сети")
            else localized(R.string.diagnosis_show_codes, "Показать коды сети"))
    }
    if (expanded) {
        if (findings.noLteVoice) Text("VOPS_NOT_SUPPORTED · " + findingLabel(findings.lteAt, oldLte), style = t.bodySmall)
        if (findings.wifiUnknown) Text("IWLAN_USER_UNKNOWN · " + findingLabel(findings.wifiAt, oldWifi), style = t.bodySmall)
    }
}
