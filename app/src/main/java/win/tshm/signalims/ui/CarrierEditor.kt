package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.control.HeaderFrame
import win.tshm.signalims.localized
import androidx.compose.foundation.layout.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import win.tshm.signalims.control.*

private fun titles(mask: Int) = Option.entries.filter { it.bit and mask != 0 }.joinToString { it.title }
private enum class Action { APPLY, ROLLBACK, RESTART }

internal val quickMask = listOf(Option.LTE, Option.WIFI, Option.NR, Option.FOUR_G, Option.WIFI_ICON, Option.WIFI_NAME)
    .fold(0) { bits, option -> bits or option.bit }

internal fun LineState.initialSelection(): Int = when {
    cleanStart() -> quickMask
    deniedProfile() && profileCode == 0 && canResume() -> quickMask
    !profileSaved && profileCode == 0 && restore == null && !pending -> quickMask
    else -> proposal()?.selection ?: 0
}

internal fun LineState.quickApply(draft: Int): Boolean =
    draft == quickMask && editableProfile() && !pending && (cleanStart() ||
        (profileCode == 0 && (!profileSaved || (canResume() && (deniedProfile() || proposal()?.selection == quickMask)))))

internal fun LineState.deniedProfile() = legacyDenied && profileMissing

// Only offer voice services explicitly selected, available in the active profile and currently off.
internal fun LineState.availableSelection(draft: Int): Int {
    // A native subset is only a fallback after the legacy writer was denied.
    // A normal Apply must honor every selected option, including the preset.
    if (!editableProfile() || !deniedProfile()) return 0
    val enabled = Settings(volte == true, vowifi == true).bits
    val subset = draft and availableVoice and 3 and enabled.inv()
    return if (subset != 0 && canUseNative(Plan(subset, false))) subset else 0
}

internal fun LineState.canResume() = profileMissing && profileSaved && initialCalls != null &&
    (cleanStart() || initialCalls == Settings(volte == true, vowifi == true) || restore != null) &&
    volte != null && vowifi != null && profileError == null && !conflict

internal fun LineState.canUseNative(target: Plan) = (!profileSaved ||
    (canResume() && (initialCalls == Settings(volte == true, vowifi == true) ||
        (initialCalls == restore && !pending)))) &&
    target.mask and availableVoice == target.mask && target.mask and 3 == target.mask

internal fun LineState.proposal() = Plan.decode(if (profileMissing) nextCode.takeIf { it != 0 } ?: profileCode else profileCode)

internal fun LineState.editableProfile() = blocked == null && profileError == null && profileBase != null &&
    volte != null && vowifi != null && !conflict && ((!profilePending && !profileMissing) || canResume())

private val extraSwitches = setOf(Option.NR_PLUS, Option.NR_SIGNAL, Option.VT)

internal val groups get() = listOf(
    localized(R.string.profile_sim, "Профиль SIM") to listOf(Option.LTE, Option.WIFI, Option.NR),
    localized(R.string.editor_carrier_services, "Услуги оператора") to listOf(Option.ROAM, Option.CROSS, Option.UT, Option.APN, Option.VT),
    localized(R.string.network_nr_title, "Сеть 5G") to nrModes + listOf(Option.NR_PLUS, Option.NR_SIGNAL),
    localized(R.string.editor_display, "Отображение") to listOf(Option.IMS, Option.RADIO, Option.FOUR_G, Option.FOUR_LTE,
        Option.LTE_PLUS, Option.HIDE_LTE_PLUS, Option.WIFI_ICON, Option.WIFI_NAME, Option.WIFI_SHORT, Option.WIFI_CALLING),
)

@Composable
private fun Section(name: String, body: @Composable ColumnScope.() -> Unit) {
    GroupHeading(name) {}
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth(), content = body)
    }
}

@Composable
private fun ProbeButton(report: String?, enabled: Boolean, check: () -> Unit) {
    if (android.os.Build.VERSION.SDK_INT < 34) return
    TextButton(onClick = check, enabled = enabled) {
        Text(localized(R.string.editor_check_access, "Проверить доступ"))
    }
    if (report != null) Text(report, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun CarrierEditor(sim: SimSummary, line: LineState, state: ControlState, controller: ImsController,
                          refresh: () -> Unit, network: () -> Unit, hasSecondSim: Boolean = false,
                          checking: Boolean = false, journal: VoiceJournal? = null, resolving: Boolean = false,
                          reconnecting: Boolean = false, displayTime: Long? = null,
                          diagnosis: DiagnosisNavigation = remember { DiagnosisNavigation() },
                          header: androidx.compose.runtime.MutableState<HeaderFrame?>? = null,
                          registering: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val policy = line.nrMode ?: sim.nr
    val simMessage = state.messageFor(sim.subId)
    val busy = state.busy || checking || reconnecting
    val hasReading = !checking && (line.blocked != NO_WIFI || line.offlineLive)
    val activeVoice = line.activeVoiceMask(checking)
    val waiting = state.watching == sim.subId
    val callsOnly = !line.profileSaved && line.restore != null
    val current = if (line.profileMissing) null else Plan.decode(line.profileCode)
    val mask = current?.selection ?: 0
    val proposed = line.proposal()
    val initial = line.initialSelection()
    var draft by remember(proposed, line.profileMissing, line.profileSaved, line.deniedProfile()) {
        mutableIntStateOf(initial)
    }
    val defaultKeep = if (line.autoPaused || current != null || line.restore != null) line.autoRestore else true
    var keep by remember(proposed, line.profileMissing, defaultKeep) { mutableStateOf(defaultKeep) }
    val basis = remember(line) { line.editBasis() }
    var action by remember(basis, busy) { mutableStateOf<Action?>(null) }
    val ready = !busy && line.blocked == null && line.profileError == null && line.profileBase != null &&
        line.volte != null && line.vowifi != null && !line.conflict
    val edit = !busy && !waiting && !line.externalProfile && line.editableProfile()
    // A boot decision is local. Never request a persistent system write for a new plan.
    val target = if (draft != 0) current?.takeIf { it.selection == draft } ?: Plan.session(draft) else null
    val direct = target != null && line.canUseNative(target)
    val changed = current != target
    val voice = draft and 3
    val needsEnable = (voice and 1 != 0 && line.volte == false) || (voice and 2 != 0 && line.vowifi == false)
    val nativeAlreadyOn = direct && !needsEnable && !line.pending && !line.profileMissing
    val denied = line.deniedProfile()
    val available = line.availableSelection(draft)
    val quick = line.quickApply(draft)
    val settingsOnly = denied && !direct && available == 0
    val canApply = edit && target != null && (!denied || direct) && !nativeAlreadyOn && (changed || needsEnable || line.pending)
    val canReset = !busy && !waiting && line.blocked == null
    val issue = when {
        line.profileError != null -> line.profileError
        line.blocked == NO_WIFI -> null
        line.blocked != null -> line.blocked
        line.volte == null || line.vowifi == null -> localized(R.string.editor_refresh_sim_status_to_check_calls, "Обновите статус SIM, чтобы проверить звонки.")
        line.conflict -> localized(R.string.editor_calls_changed_in_android_check_sim, "Звонки изменены в Android. Проверьте текущие настройки SIM.")
        line.profileMissing && !line.canResume() -> localized(R.string.editor_refresh_sim_status_before_applying, "Обновите статус SIM перед применением.")
        line.profilePending && !line.canResume() -> localized(R.string.editor_changes_unconfirmed_restore_carrier_settings, "Android не подтвердил изменения. Верните настройки оператора.")
        else -> null
    }
    val scroll = rememberScrollState()
    val diagnose = diagnosis.visible
    var tools by remember { mutableStateOf(false) }
    var presets by remember(sim.identity) { mutableStateOf(false) }
    var showingHistory by remember(journal) { mutableStateOf(false) }
    var disabling by remember { mutableStateOf(false) }
    var returnOffset by remember { mutableIntStateOf(-1) }
    val detail = (showingHistory && journal != null) || tools || diagnose || presets
    LaunchedEffect(detail) {
        if (detail) return@LaunchedEffect
        val target = returnOffset
        if (target < 0) return@LaunchedEffect
        // Text and the footer may be measured in different frames. Wait for
        // the actual range, instead of restoring into a shorter first layout.
        repeat(2) { withFrameNanos { } }
        withTimeoutOrNull(300) {
            snapshotFlow { scroll.maxValue }.first { it >= target && it != Int.MAX_VALUE }
        }
        if (!scroll.isScrollInProgress) scroll.scrollTo(target)
        returnOffset = -1
    }
    if (showingHistory && journal != null) {
        HistoryPage(journal, sim.name, diagnose = { showingHistory = false; diagnosis.open(sim.identity) }) { showingHistory = false }
        return
    }
    if (disabling) DisableRestoreDialog(controller) { disabling = false }
    if (diagnose && sim.identity != null) {
        DiagnosisPage(sim.name, sim.identity, controller, line.blocked != NO_WIFI && !reconnecting, line, nr = policy, isYandex = sim.yandexSim, sim = sim, journal = journal, navigation = diagnosis) { diagnosis.close() }
        return
    }
    if (presets && !line.externalProfile) {
        PresetPage(draft, hasSecondSim, edit && !denied, { presets = false }) { selected ->
            if (edit && !denied) {
                draft = selected
                returnOffset = 0
                presets = false
            }
        }
        return
    }
    if (tools) {
        DetailPage(localized(R.string.editor_connection_and_diagnostics, "Подключение и диагностика"), { tools = false }) {
            SettingsGroup(localized(R.string.diagnostics_title, "Диагностика")) {
                if (sim.identity != null) DiagnoseButton(!busy && !waiting) { diagnosis.open(sim.identity) }
                if (journal != null) {
                    Row(Modifier.fillMaxWidth().testTag("toolsHistory").clickable { showingHistory = true }
                        .heightIn(min = 52.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(localized(R.string.history_title, "История переключений"), Modifier.weight(1f), style = t.titleMedium)
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                }
                CarrierDirectory(sim)
                if (!line.externalProfile) TextButton(onClick = { tools = false; action = Action.RESTART },
                    enabled = canReset) { Text(localized(R.string.editor_restart_ims, "Перезапустить IMS")) }
            }
            SettingsGroup(localized(R.string.wireless_connection_settings, "Настройки подключения")) {
                Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(sim.name, style = t.titleMedium)
                        Text(if (line.blocked == NO_WIFI) localized(R.string.editor_no_wi_fi_connection, "Нет подключения по Wi-Fi") else localized(R.string.editor_wireless_debugging_connected, "Беспроводная отладка подключена"), style = t.bodyMedium)
                    }
                    HelpButton(localized(R.string.editor_phone_access, "Доступ к телефону"), ACCESS_HELP)
                }
                ProbeButton(state.diagnostics[sim.subId], canReset) {
                    controller.checkSupport(sim.subId, sim.slot)
                }
                TextButton(onClick = { tools = false; network() }, enabled = !busy) {
                    Text(localized(R.string.editor_android_sim_settings, "Настройки SIM в Android"))
                }
                TextButton(onClick = { tools = false; controller.disconnect() }, enabled = !busy) {
                    Text(localized(R.string.editor_disconnect_from_adb, "Отключиться от ADB"))
                }
            }
            val rollback = !line.externalProfile && (callsOnly || (line.profileSaved && (!line.profileMissing || line.restore != null)))
            if (state.autoCount > 0 || rollback) SettingsGroup(localized(R.string.recovery_title, "Восстановление")) {
                if (state.autoCount > 0) {
                    Text(localized(R.string.disconnect_keeps_restore, "Отключение от ADB не отменяет автоприменение после перезагрузки. Его можно выключить отдельно."),
                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = t.bodyMedium, color = c.onSurfaceVariant)
                    TextButton(onClick = { disabling = true }, enabled = !busy) {
                        Text(localized(R.string.wireless_disable_automatic_restore_for_all_sims, "Отключить автоприменение для всех SIM"))
                    }
                }
                if (rollback) {
                    if (state.autoCount > 0) HorizontalDivider()
                    TextButton(onClick = { tools = false; action = Action.ROLLBACK }, enabled = ready,
                        colors = ButtonDefaults.textButtonColors(contentColor = c.error)) {
                        Text(if (callsOnly) localized(R.string.editor_restore_call_settings, "Вернуть настройки звонков") else localized(R.string.editor_restore_carrier_settings, "Вернуть настройки оператора"))
                    }
                }
            }
        }
        return
    }
    val calls = line.enabledCalls()
    val hints = if (!line.previousOnly && !busy && !waiting && !resolving && line.registered == false &&
        line.blocked == null && issue == null) line.findings.forCalls(calls) else NetworkFindings()
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(submitted, busy) {
        if (submitted && !busy) {
            scroll.scrollTo(0)
            submitted = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag("options").verticalScroll(scroll).padding(horizontal = 16.dp)) {
            VoiceHeader(sim, line, busy, waiting, checking, refresh, resolving,
                if (journal == null) null else ({ returnOffset = scroll.value; showingHistory = true }),
                refreshing = !checking && (busy || waiting), findings = hints, displayTime = displayTime,
                journal = journal, header = header, registering = registering)
            if (line.externalProfile) {
                Text(localized(R.string.editor_another_app_changed_these_settings_read, "Настройки изменены другим приложением. Доступен только просмотр."),
                    Modifier.padding(12.dp), style = t.bodyMedium, color = c.onSurfaceVariant)
            } else if (issue != null) Text(issue, Modifier.padding(top = 8.dp), color = c.error, style = t.bodyMedium)
            if (denied && issue == null) {
                Surface(color = c.secondaryContainer, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(localized(R.string.editor_last_attempt_android_blocked_changes, "Прошлая попытка · Android отклонил запись"), style = t.titleSmall)
                        Text(when {
                            available != 0 -> localized(R.string.editor_you_can_enable_1_without_changing, "Можно включить ${titles(available)} без изменения профиля. Остальные параметры останутся прежними.", titles(available))
                            direct -> localized(R.string.editor_selected_services_are_already_available_check, "Выбранные услуги уже доступны в профиле. Можно проверить настройки звонков.")
                            line.availableVoice == 0 && sim.profile.bothVoiceBlocked() ->
                                localized(R.string.editor_this_profile_blocks_volte_and_vowifi, "Профиль этой SIM не разрешает VoLTE и VoWiFi. Даже включённый переключатель не активирует услугу.")
                            line.availableVoice == 0 -> localized(R.string.editor_could_not_confirm_calling_availability_check, "Не удалось подтвердить доступность звонков. Нажмите «Проверить» после подключения SIM.")
                            else -> localized(R.string.editor_none_of_the_selected_features_can, "Среди выбранных функций нет доступных для включения. Проверьте состояние звонков выше.")
                        }, style = t.bodyMedium)
                    }
                }
            } else if (!line.externalProfile && line.lastFailure != null && !line.cleanStart() &&
                simMessage == null && line.blocked != NO_WIFI) {
                Text(localized(R.string.editor_last_attempt, "Последняя попытка · ") + line.lastFailure,
                    Modifier.padding(top = 8.dp), color = c.error, style = t.bodyMedium)
            }
            if (line.autoPaused) {
                Text(localized(R.string.restore_paused, "Автоприменение приостановлено. Проверьте профиль и включите его снова в разделе «После перезагрузки»."),
                    Modifier.padding(top = 8.dp), color = c.error, style = t.bodyMedium)
            }
            if (hasReading && line.blocked != NO_WIFI && simMessage != null) {
                Text(simMessage, Modifier.padding(start = 4.dp, top = 8.dp), style = t.bodyMedium, color = c.onSurfaceVariant)
            }
            val language = win.tshm.signalims.appLanguage()
            val separateCheck = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f ||
                androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 360
            val checkLabel = if (busy || waiting) androidx.compose.ui.res.stringResource(R.string.check_pending)
                else localized(R.string.self_check, "Самодиагностика")
            val showDiagnosis = { returnOffset = scroll.value; diagnosis.open(sim.identity) }
            if (separateCheck && sim.identity != null) {
                Spacer(Modifier.height(8.dp))
                FilledTonalButton(onClick = showDiagnosis, enabled = !busy && !waiting,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("quickDiagnosis")) {
                    Text(checkLabel)
                }
            }
            for ((title, options) in remember(language) { groups }) {
                val readOnly = line.blocked == NO_WIFI && Option.LTE in options
                GroupHeading(if (readOnly) null else title, leading = {
                    if (readOnly) {
                        Surface(shape = RoundedCornerShape(50), color = c.secondaryContainer,
                            contentColor = c.onSecondaryContainer, modifier = Modifier.widthIn(max = 160.dp).testTag("readOnly")) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Icon(Icons.Rounded.Lock, localized(R.string.offline_read_only, "Для изменений нужен Wi-Fi"),
                                    Modifier.size(14.dp))
                                Text(localized(R.string.profile_read_only, "Только просмотр"), style = t.labelMedium)
                            }
                        }
                    }
                }) {
                    if (Option.LTE in options && sim.identity != null && !separateCheck) {
                        TextButton(onClick = showDiagnosis,
                            modifier = Modifier.testTag("quickDiagnosis").widthIn(max = 174.dp),
                            enabled = !busy && !waiting) {
                            Text(checkLabel, style = t.labelLarge)
                        }
                    } else if (Option.NR_BOTH in options) NrGuide(title, policy)
                    else if (line.externalProfile) GroupHelp(title, options, readOnly)
                }
                if (Option.LTE in options && !line.externalProfile) {
                    Text(androidx.compose.ui.res.stringResource(R.string.voice_switch_help),
                        Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
                        style = t.bodyMedium, color = c.onSurfaceVariant)
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val rows = remember(options, line.externalProfile) {
                        options.filterNot { it == Option.NR_NSA || it == Option.NR_SA || it in displayAlternatives ||
                            (!line.externalProfile && it == Option.FOUR_LTE) }
                    }
                    for ((i, option) in rows.withIndex()) {
                        val on = draft and option.bit != 0
                        val pending = (draft xor mask) and option.bit != 0
                        val active = option.bit and activeVoice != 0
                        // A saved preference is independent of the current calling route.
                        val showStatus = hasReading && active
                        val subtitle = when {
                            !showStatus && option == Option.LTE -> localized(R.string.editor_4g_calling, "Звонки по 4G")
                            !showStatus && option == Option.WIFI -> localized(R.string.editor_wi_fi_calling, "Звонки по Wi-Fi")
                            !showStatus && option == Option.NR -> localized(R.string.editor_5g_sa_calling, "Звонки по 5G SA")
                            option == Option.CROSS && !hasSecondSim -> localized(R.string.need_second_sim, "Нужна вторая активная SIM")
                            option == Option.LTE -> line.serviceStatus("4G", line.lteVoice)
                            option == Option.WIFI -> line.serviceStatus("Wi-Fi", line.wifiVoice)
                            option == Option.NR -> line.serviceStatus("5G SA", line.nrVoice)
                            pending && !on -> localized(R.string.editor_carrier_default, "По умолчанию у оператора")
                            option == Option.ROAM -> localized(R.string.editor_wi_fi_calls_may_cost_more, "Звонки по Wi-Fi могут стоить дороже")
                            option == Option.IMS -> localized(R.string.editor_in_android_settings, "В настройках Android")
                            option == Option.RADIO -> localized(R.string.editor_show_when_connected_to_wi_fi, "Показывать при подключении к Wi-Fi")
                            option == Option.CROSS -> localized(R.string.editor_use_its_mobile_data, "Через её мобильный интернет")
                            option == Option.UT -> localized(R.string.editor_call_forwarding_and_waiting, "Переадресация и ожидание вызова")
                            !on && !pending && option in sim.matchingDisplay && option == Option.NR_SIGNAL ->
                                localized(R.string.nr_bars_same, "В профиле уже такая шкала")
                            !on && !pending && option in sim.matchingDisplay && option == Option.NR_PLUS ->
                                localized(R.string.nr_icon_same, "В профиле уже такое правило для значка")
                            option in extraSwitches -> option.hint
                            option == Option.APN -> localized(R.string.editor_allow_new_access_points, "Разрешить добавлять точки доступа")
                            else -> ""
                        }
                        val top = if (i == 0) 24.dp else 6.dp
                        val bottom = if (i == rows.lastIndex) 24.dp else 6.dp
                        val tone = if (active) c.primary.copy(alpha = 0.17f).compositeOver(c.surfaceContainer)
                            else c.surfaceContainer
                        // Read the animation in the draw phase. Only the changing rows repaint.
                        val background = if (option.bit and 7 != 0 && hasReading)
                            animateColorAsState(tone, tween(200), label = "voice background") else null
                        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(top, top, bottom, bottom),
                            color = if (background == null) tone else Color.Transparent) {
                            Box(if (background == null) Modifier else Modifier.drawBehind { drawRect(background.value) }) {
                                if (line.externalProfile) {
                                    val modes = option == Option.NR_BOTH
                                    val label = if (option == Option.LTE_PLUS) plusTitle else if (option == Option.WIFI_NAME) wifiTitle else if (modes) localized(R.string.nr_in_profile, "Режимы 5G в профиле SIM") else option.title
                                    val value = if (modes) policy.label else sim.options[option] ?: localized(R.string.editor_unknown, "Нет данных")
                                    val row = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                        .semantics(mergeDescendants = true) {}.padding(horizontal = 18.dp, vertical = 10.dp)
                                    Row(row, verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                                            Text(label, style = t.titleMedium)
                                            Text(value, style = t.bodyMedium, color = c.onSurfaceVariant)
                                        }
                                        if (modes) NrGuide(label, policy) else HelpButton(label, option.explanation)
                                    }
                                } else if (option == Option.NR_BOTH) {
                                    NrSelection(draft, initial, edit && !denied, policy, submitted && busy) { draft = it }
                                } else if (option == Option.FOUR_G) {
                                    NetworkLabel(draft, initial, edit) { draft = it }
                                } else if (option == Option.LTE_PLUS || option == Option.WIFI_NAME) {
                                    val plus = option == Option.LTE_PLUS
                                    DisplaySelection(draft, initial, edit && !denied,
                                        if (plus) LTE_PLUS_MASK else WIFI_LABEL_MASK,
                                        if (plus) "ltePlus" else "wifiLabel",
                                        if (plus) plusTitle else wifiTitle, option.explanation,
                                        if (plus) listOf(Option.LTE_PLUS, Option.HIDE_LTE_PLUS)
                                        else listOf(Option.WIFI_NAME, Option.WIFI_SHORT, Option.WIFI_CALLING)
                                    ) { draft = it }
                                } else SettingRow(option.title, subtitle, on,
                                    edit && (option != Option.CROSS || hasSecondSim || on) &&
                                        (!denied || option !in extraSwitches),
                                    changed = (draft xor initial) and option.bit != 0, active = active,
                                    help = { option.explanation }) {
                                    draft = option.toggle(draft, it)
                                }
                            }
                        }
                    }
                }
            }
            if (!line.externalProfile || line.autoRestore) Section(localized(R.string.boot_after_restart, "После перезагрузки")) {
                if (!line.externalProfile && current == null && ((target != null && !nativeAlreadyOn) || line.restore == null)) {
                    SettingRow(localized(R.string.restore_apply_automatically, "Применять автоматически"), when {
                        settingsOnly -> localized(R.string.editor_available_after_applying_settings, "Доступно после успешного применения")
                        keep -> localized(R.string.restore_via_wi_fi_and_wireless_debugging, "Через Wi-Fi и беспроводную отладку")
                        else -> localized(R.string.editor_do_not_reapply, "Не применять повторно")
                    }, keep && !settingsOnly, edit && !settingsOnly, help = { PERSIST_HELP }) { keep = it }
                } else AutoRestore(sim, line, busy || line.blocked == NO_WIFI, controller)
                if (line.autoRestore) {
                    RestoreNotifications()
                    sim.identity?.let { LastRestore(it) }
                }
            }
            if (!line.externalProfile) Row(Modifier.fillMaxWidth().testTag("presets")
                .clickable(enabled = !busy && !waiting) { returnOffset = scroll.value; presets = true }
                .heightIn(min = 56.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(localized(R.string.preset_title, "Мои наборы"), Modifier.weight(1f), style = t.titleMedium)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("tools").clickable(enabled = !busy) { returnOffset = scroll.value; tools = true }
                .heightIn(min = 64.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Settings, null, tint = c.onSurfaceVariant)
                Text(localized(R.string.editor_connection_and_diagnostics, "Подключение и диагностика"), Modifier.weight(1f).padding(horizontal = 12.dp), style = t.titleMedium)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
            }
            Spacer(Modifier.height(16.dp))
        }

        // A separate layout slot keeps even the last switch clear of the action and gesture area.
        val narrow = !direct && available != 0
        val clear = target == null && current != null
        val next = when {
            busy || line.externalProfile || settingsOnly -> null
            narrow && edit -> localized(R.string.editor_enable_only, "Включить только ") + titles(available)
            clear && ready -> localized(R.string.editor_restore_carrier_settings, "Вернуть настройки оператора")
            canApply -> localized(R.string.editor_apply, "Применить")
            else -> null
        }
        val undo = draft != initial || (current == null && keep != defaultKeep)
        if (next != null || (undo && edit && !line.externalProfile)) {
            Surface(color = c.surfaceContainerHigh, shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("actions")) {
                    if (quick && canApply) Text(
                        if (keep) localized(R.string.editor_automatic_restore_is_on_service_may, "Автоприменение включено. Возможен перерыв связи.")
                        else localized(R.string.editor_until_restart_service_may_be_interrupted, "До перезагрузки. Возможен перерыв связи."),
                        Modifier.padding(start = 6.dp, end = 6.dp, bottom = 8.dp), style = t.bodySmall,
                        color = c.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (undo) TextButton(onClick = {
                            draft = initial
                            keep = defaultKeep
                        }, modifier = Modifier.testTag("discard")) { Text(localized(R.string.restore_cancel, "Отмена")) }
                        if (next == null) {
                            Text(if (draft == 0) localized(R.string.editor_select_at_least_one_feature, "Выберите хотя бы одну функцию") else if (nativeAlreadyOn) localized(R.string.editor_already_enabled_in_android, "Уже включено в Android") else localized(R.string.editor_cannot_change_this_setting, "Изменение недоступно"), Modifier.weight(1f), style = t.bodyMedium)
                        } else Button(onClick = {
                            val live = controller.state.value
                            if (live.busy || !live.connected || live.lines[sim.subId]?.editBasis() != basis) return@Button
                            if (narrow) {
                                submitted = true
                                controller.unlock(sim.subId, line, Plan.session(available), keep, true)
                            } else if (quick && canApply) {
                                submitted = true
                                controller.unlock(sim.subId, line, target, keep, direct)
                            } else action = when {
                                clear -> Action.ROLLBACK
                                else -> Action.APPLY
                            }
                        }, modifier = Modifier.weight(1f).heightIn(min = 54.dp).testTag("apply")) {
                            Text(next, style = t.titleMedium)
                        }
                    }
                }
            }
        }
    }
    val decision = action ?: return
    AlertDialog(
        onDismissRequest = { action = null },
        title = { Text(when (decision) {
            Action.ROLLBACK -> localized(R.string.editor_restore_original_settings, "Вернуть исходные настройки?")
            Action.RESTART -> localized(R.string.editor_restart_ims_212, "Перезапустить IMS?")
            Action.APPLY -> localized(R.string.editor_apply_selected_settings, "Применить выбранное?")
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(sim.name + " · " + sim.location, style = t.titleMedium)
                when (decision) {
                    Action.ROLLBACK -> {
                        Text(if (callsOnly) localized(R.string.editor_previous_call_settings_will_be_restored, "Вернутся прежние настройки звонков этой SIM. Автоприменение отключится.")
                            else localized(R.string.editor_previous_call_settings_and_carrier_profile, "Вернутся прежние настройки звонков и профиль оператора. Автоприменение отключится."))
                        (line.initialCalls ?: line.restore)?.let { Text(localized(R.string.editor_before_changes_nvolte_1_vowifi_2, "До изменений\nVoLTE — ${status(it.volte)} · VoWiFi — ${status(it.vowifi)}", status(it.volte), status(it.vowifi))) }
                    }
                    Action.RESTART -> Text(localized(R.string.editor_your_phone_will_reconnect_the_calling, "Телефон заново подключит службу звонков для этой SIM. Настройки останутся прежними."))
                    Action.APPLY -> {
                        val added = draft and mask.inv()
                        // Replacing a setting does not return it to the carrier.
                        val removed = removedChoices(mask, draft)
                        if (added != 0) Text(localized(R.string.editor_enable, "Включить — ") + titles(added), color = c.primary)
                        if (removed != 0) Text(localized(R.string.editor_let_the_carrier_decide, "Вернуть выбор оператору — ") + titles(removed))
                        if (removed and 3 != 0) Text(localized(R.string.editor_this_will_not_turn_off_calls, "Эта операция не выключает звонки в настройках Android."))
                        if (needsEnable) Text(localized(R.string.editor_enable_calls_in_android, "Будут включены звонки в Android — ") +
                            titles(voice and Settings(line.volte == true, line.vowifi == true).bits.inv()))
                        if (direct) Text(localized(R.string.editor_the_carrier_profile_will_stay_the, "Профиль оператора останется прежним."))
                        if (added and 2 != 0) Text(localized(R.string.editor_check_your_carrier_s_wi_fi, "Проверьте условия звонков по Wi-Fi у оператора."))
                        if (added and NR_MODE_MASK != 0) Text(nrLimit)
                        if (warnNsaVoice(draft)) Text(nrVoiceWarning)
                        if (added and Option.VT.bit != 0) Text(Option.VT.explanation)
                        if (draft and 40 != 0) Text(localized(R.string.editor_roaming_or_data_on_the_other, "Возможны расходы в роуминге или за трафик второй SIM."))
                        Text(if (keep) localized(R.string.editor_settings_will_be_applied_after_restart, "После перезагрузки настройки применятся автоматически при доступной беспроводной отладке.")
                            else localized(R.string.editor_automatic_restore_is_off, "Автоприменение выключено."))
                    }
                }
                Text(localized(R.string.editor_service_may_be_interrupted_briefly, "Связь может ненадолго прерваться."), color = c.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val live = controller.state.value
                if (live.connected && !live.busy && live.watching != sim.subId &&
                    live.lines[sim.subId]?.editBasis() == basis) {
                    submitted = true
                    when (decision) {
                        Action.ROLLBACK -> if (ready) {
                            if (callsOnly) controller.restoreCalls(sim.subId, line)
                            else controller.resetProfile(sim.subId, line)
                        }
                        Action.RESTART -> if (canReset) controller.reconnect(sim.subId, line)
                        Action.APPLY -> if (canApply) controller.unlock(sim.subId, line, target, keep, direct)
                    }
                }
                action = null
            }) { Text(when (decision) {
                Action.APPLY -> localized(R.string.editor_apply, "Применить")
                Action.ROLLBACK -> localized(R.string.editor_restore, "Вернуть")
                Action.RESTART -> localized(R.string.editor_restart, "Перезапустить")
            }) }
        },
        dismissButton = { TextButton(onClick = { action = null }) { Text(localized(R.string.restore_cancel, "Отмена")) } },
    )
}

private val labelMask = Option.FOUR_G.bit or Option.FOUR_LTE.bit

internal fun networkLabel(draft: Int, label: Int): Int {
    require(label == 0 || label == Option.FOUR_G.bit || label == Option.FOUR_LTE.bit)
    return (draft and labelMask.inv()) or label
}

@Composable
private fun NetworkLabel(draft: Int, initial: Int, enabled: Boolean, change: (Int) -> Unit) {
    val choices = mapOf(0 to localized(R.string.editor_carrier_default, "По умолчанию у оператора"),
        Option.FOUR_G.bit to "4G", Option.FOUR_LTE.bit to "4G LTE")
    val title = localized(R.string.network_label, "Значок сети LTE")
    ChoiceRow(draft, initial, enabled, labelMask, "networkLabel", title, choices,
        Option.FOUR_G.explanation + "\n\n" + Option.FOUR_LTE.explanation, Option.FOUR_G.explanation) {
        change(networkLabel(draft, it))
    }
}

private val plusTitle get() = localized(R.string.plus_title, "Значок LTE+")
private val wifiTitle get() = localized(R.string.display_wifi_title, "Имя оператора при VoWiFi")
internal val displayAlternatives = setOf(Option.HIDE_LTE_PLUS, Option.WIFI_SHORT, Option.WIFI_CALLING)

internal fun removedChoices(mask: Int, draft: Int): Int =
    listOf(NR_MODE_MASK, labelMask, WIFI_LABEL_MASK, LTE_PLUS_MASK).fold(mask and draft.inv()) { removed, group ->
        if (draft and group != 0) removed and group.inv() else removed
    }

@Composable
private fun DisplaySelection(draft: Int, initial: Int, enabled: Boolean, group: Int, tag: String,
                             title: String, help: String, options: List<Option>, change: (Int) -> Unit) {
    val choices = mapOf(0 to localized(R.string.editor_carrier_default, "По умолчанию у оператора")) +
        options.associate { it.bit to it.title }
    ChoiceRow(draft, initial, enabled, group, tag, title, choices, help, help) {
        change((draft and group.inv()) or it)
    }
}

@Composable
private fun ChoiceRow(draft: Int, initial: Int, enabled: Boolean, group: Int, tag: String, title: String,
                      choices: Map<Int, String>, help: String, hint: String, change: (Int) -> Unit) {
    val selected = draft and group
    val changed = (draft xor initial) and group != 0
    var open by remember(enabled) { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(enabled = enabled) { open = true }
        .padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = t.titleMedium, color = if (changed) c.primary else c.onSurface)
            Text(choices.getValue(selected) + if (changed) localized(R.string.toggle_not_applied, ", не применено") else "",
                style = t.bodyMedium, color = c.onSurfaceVariant)
        }
        HelpButton(title, help)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                Text(hint, style = t.bodyMedium, modifier = Modifier.padding(bottom = 8.dp))
                for ((value, label) in choices) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .selectable(selected == value, role = Role.RadioButton, onClick = {
                            change(value)
                            open = false
                        }), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == value, onClick = null)
                        Text(label, Modifier.padding(start = 16.dp), style = t.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(localized(R.string.restore_cancel, "Отмена")) } },
    )
}

// This marker belongs to Android’s last confirmed reading, independent of the draft switches.
internal fun LineState.activeVoiceMask(checking: Boolean): Int =
    if (previousOnly || checking || (blocked == NO_WIFI && !offlineLive)) 0 else voiceSnapshot().confirmedVoice

internal fun LineState.serviceStatus(network: String, available: Boolean?): String {
    val status = when {
        previousOnly || (blocked == NO_WIFI && !offlineLive) || registered == null || available == null -> localized(R.string.editor_unknown, "Нет данных")
        registered && available -> localized(R.string.voice_available_now, "Доступно сейчас")
        else -> localized(R.string.voice_inactive_now, "Сейчас неактивно")
    }
    return "$network · $status"
}
