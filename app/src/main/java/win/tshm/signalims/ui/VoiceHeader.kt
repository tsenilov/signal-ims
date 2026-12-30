package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import win.tshm.signalims.control.HeaderFrame
import win.tshm.signalims.control.HeaderTitle
import win.tshm.signalims.control.FrameLoss
import win.tshm.signalims.control.LineState
import win.tshm.signalims.control.NO_WIFI
import win.tshm.signalims.control.Snapshot
import win.tshm.signalims.control.NetworkFindings

internal fun Snapshot.voiceTitle() = when {
    registered == null -> localized(R.string.voice_unknown_status, "Статус неизвестен")
    registered == false -> localized(R.string.voice_ims_not_registered, "Нет регистрации IMS")
    confirmedVoice == 4 -> localized(R.string.voice_nr, "Голос по 5G")
    confirmedVoice > 4 -> technologies
    confirmedVoice == 3 -> localized(R.string.voice_voice_over_4g_and_wi_fi, "Голос по 4G и Wi-Fi")
    confirmedVoice == 2 -> localized(R.string.voice_voice_over_wi_fi, "Голос по Wi-Fi")
    confirmedVoice == 1 -> localized(R.string.voice_voice_over_4g, "Голос по 4G")
    else -> localized(R.string.voice_ims_registered, "IMS зарегистрирован")
}

// Full-bleed app marks and transparent symbols need different optical insets.
// The adjacent heading already supplies the accessible name.
@Composable
internal fun OperatorMark(operator: Operator, name: String, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val logo = operator.logo
    val background = when (logo) {
        null -> colors.secondaryContainer
        R.drawable.carrier_yandex -> Color.Transparent
        R.drawable.carrier_mts -> Color(0xFFFF0032)
        R.drawable.carrier_next -> Color(0xFF151443)
        else -> Color.White
    }
    Surface(
        modifier = Modifier.size(if (compact) 36.dp else 50.dp),
        shape = RoundedCornerShape(if (compact) 12.dp else 16.dp),
        color = background,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (logo == R.drawable.carrier_win) {
                // The symbol occupies the left 46 x 51 px of the official horizontal logo.
                Image(painterResource(logo), contentDescription = null,
                    contentScale = ContentScale.Crop, alignment = AbsoluteAlignment.CenterLeft,
                    modifier = if (compact) Modifier.size(21.dp, 23.dp) else Modifier.size(29.dp, 32.dp))
            } else if (logo != null) {
                val inset = when (logo) {
                    R.drawable.carrier_mts, R.drawable.carrier_next -> 6.dp
                    else -> if (operator.inset) 9.dp else 0.dp
                }
                Image(painterResource(logo), contentDescription = null,
                    modifier = Modifier.fillMaxSize().padding(if (compact) inset * .72f else inset))
            } else {
                Text(name.take(1), style = MaterialTheme.typography.headlineSmall,
                    color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)
            }
        }
    }
}

internal fun LineState.voiceSnapshot() = Snapshot(volte, vowifi, registered, lteVoice, wifiVoice, nrVoice)

@Composable
internal fun sampleTime(at: Long): String {
    val context = androidx.compose.ui.platform.LocalContext.current
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val skeleton = if (android.text.format.DateFormat.is24HourFormat(context)) "Hms" else "hms"
    val format = remember(locale, skeleton) {
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
        java.text.SimpleDateFormat(pattern, locale)
    }
    return remember(format, at) { format.format(java.util.Date(at)) }
}

internal fun LineState.frameLoss(checking: Boolean, resolving: Boolean): FrameLoss? = when {
    checking -> FrameLoss.HANDOVER
    blocked == NO_WIFI && !offlineLive -> FrameLoss.PAUSED
    resolving && registered != false -> FrameLoss.RESOLVING
    registered == null -> FrameLoss.UNKNOWN
    checkedAt == null || voiceOrder <= 0L -> FrameLoss.UNTIMED
    else -> null
}

@Composable
internal fun VoiceHeader(sim: SimSummary, line: LineState, busy: Boolean, watching: Boolean,
                         checking: Boolean, refresh: () -> Unit, resolving: Boolean = false,
                         openHistory: (() -> Unit)? = null, refreshing: Boolean = false,
                         findings: NetworkFindings = NetworkFindings(), displayTime: Long? = null,
                         showRefresh: Boolean = true, accessMissing: Boolean = false,
                         journal: VoiceJournal? = null,
                         header: MutableState<HeaderFrame?>? = null, registering: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val voice = line.voiceSnapshot()
    val paused = line.blocked == NO_WIFI && !line.offlineLive
    val checkedAt = line.checkedAt
    val ready = !resolving && line.activeVoiceMask(checking) != 0 && checkedAt != null
    val id = sim.identity
    val loss = line.frameLoss(checking, resolving)
    val rechecking = resolving && loss == null && !line.previousOnly
    if (id != null && id.slot == line.slot && header != null && !line.previousOnly) {
        val frame = HeaderFrame(HeaderTitle(id, line.registered, voice.confirmedVoice, loss), line)
        DisposableEffect(header, frame) {
            header.value = frame
            onDispose { header.value = null }
        }
    }
    // Keep stale routes masked even when Android never finishes a transition.
    val progress = checking || resolving || refreshing || watching || registering
    var expired by remember(sim.identity, progress) { mutableStateOf(false) }
    LaunchedEffect(sim.identity, progress) {
        if (progress) {
            kotlinx.coroutines.delay(12_000)
            expired = true
        }
    }
    // A settings toggle or an idle missing reading cannot establish that the
    // modem is registering. Keep explicit rejections and their details visible.
    val waiting = !expired && !line.previousOnly && !checking && line.registered == null &&
        (registering || (watching && !paused))
    val previousVoice = line.previousOnly && checkedAt != null && voice.confirmedVoice != 0
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp, top = 14.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        sim.operator?.let {
            OperatorMark(it, sim.name)
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f).semantics { heading() }) {
            Text(sim.name, style = if (sim.name.length <= 11) t.headlineMedium else t.headlineSmall,
                fontWeight = FontWeight.Medium)
            Text(sim.location, style = t.bodyMedium, color = c.onSurfaceVariant)
        }
        if (showRefresh) IconButton(onClick = refresh, enabled = !busy) {
            if (refreshing && !expired && !(watching && ready)) CircularProgressIndicator(Modifier.size(22.dp).testTag("refreshing"), strokeWidth = 2.dp)
            else Icon(Icons.Rounded.Refresh, localized(R.string.voice_refresh_sim_status, "Проверить состояние SIM"))
        }
    }
    val color by animateColorAsState(when {
        ready -> c.primaryContainer
        waiting -> c.tertiaryContainer
        else -> c.surfaceContainerHigh
    })
    val compact = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f ||
        androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 360
    val history = localized(R.string.history_title, "История переключений")
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = color,
        contentColor = when {
            ready -> c.onPrimaryContainer
            waiting -> c.onTertiaryContainer
            else -> c.onSurface
        }) {
        val tap = if (openHistory == null) Modifier else Modifier.testTag("openHistory")
            .clickable(onClickLabel = history, onClick = openHistory)
        Row(tap.padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (!compact) Surface(shape = CircleShape, color = if (ready) c.primary else c.secondaryContainer) {
                Crossfade(!expired && (checking || resolving || waiting), animationSpec = tween(180), label = "voiceProgress") { pending ->
                    if (pending) CircularProgressIndicator(Modifier.padding(11.dp).size(22.dp),
                        color = c.onSecondaryContainer, strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.Phone, null, Modifier.padding(11.dp).size(22.dp))
                }
            }
            Column(Modifier.weight(1f).padding(start = if (compact) 0.dp else 14.dp, end = 2.dp)) {
                val title = when {
                    ready -> localized(R.string.voice_working_now, "Работает сейчас")
                    waiting -> localized(R.string.voice_awaiting_registration, "Ожидается регистрация IMS")
                    rechecking -> voice.voiceTitle()
                    expired && (checking || resolving) -> localized(R.string.voice_unknown_status, "Статус неизвестен")
                    checking -> localized(R.string.voice_switching, "Переключаем сеть…")
                    resolving -> localized(R.string.voice_resolving, "Уточняем сеть звонков…")
                    paused -> localized(R.string.voice_unconfirmed, "Голос не подтверждён")
                    previousVoice -> localized(R.string.voice_last_confirmation, "Последнее подтверждение")
                    line.previousOnly && line.registered == null -> localized(R.string.no_fresh_result, "Нет свежих данных")
                    line.previousOnly -> localized(R.string.update_last_check, "Последняя проверка").trimEnd()
                    else -> voice.voiceTitle()
                }
                Text(title, Modifier.testTag("voiceStatus").semantics { liveRegion = LiveRegionMode.Polite }, style = t.titleMedium)
                val detail = when {
                    ready -> voice.voiceTitle()
                    waiting -> if (checkedAt == null) null else localized(R.string.update_last_check, "Последняя проверка").trimEnd()
                    rechecking && !expired -> localized(R.string.voice_checking_registration, "Проверяем регистрацию…")
                    expired && (checking || resolving) -> localized(R.string.device_android_could_not_query_ims_refresh, "Android не выполнил запрос IMS. Обновите состояние.")
                    (checking || paused || line.registered == null) && checkedAt != null ->
                        localized(R.string.update_last_check, "Последняя проверка ").trimEnd()
                    accessMissing && line.registered == null -> history
                    paused -> androidx.compose.ui.res.stringResource(R.string.mobile_wait)
                    checking -> localized(R.string.voice_waiting_for_the_network, "Ожидаем ответа сети")
                    resolving -> localized(R.string.voice_waiting_for_the_network, "Ожидаем ответа сети")
                    line.previousOnly -> voice.voiceTitle()
                    line.registered == false && sim.yandexSim -> null
                    line.registered == false && findings.any -> findings.summary(
                        staleFinding(findings.lteAt), staleFinding(findings.wifiAt))
                    line.registered == true && (line.lteVoice == null || line.wifiVoice == null) ->
                        localized(R.string.voice_unconfirmed, "Голос не подтверждён")
                    line.registered == true -> localized(R.string.voice_voice_unavailable, "Голос пока недоступен")
                    watching && !expired -> localized(R.string.voice_checking_registration, "Проверяем регистрацию…")
                    line.offlineLive -> localized(R.string.diagnose_partial, "Для полной проверки подключите Wi-Fi и беспроводную отладку.")
                    line.externalProfile -> localized(R.string.voice_managed_outside_signal_ims, "Управление вне signal-ims")
                    line.registered == false && !watching && line.enabledCalls() != 0 ->
                        localized(R.string.no_voice_enabled, "Настройки включены. Откройте самодиагностику.")
                    line.profileCode != 0 && !line.profileMissing -> localized(R.string.voice_check_service_availability, "Проверьте доступность услуг")
                    line.editableProfile() && (line.profileMissing || !line.profileSaved) && !line.deniedProfile() ->
                        localized(R.string.voice_select_features_below, "Выберите функции ниже")
                    line.availableVoice == 0 && sim.profile.bothVoiceBlocked() -> localized(R.string.voice_calls_blocked_by_profile, "Звонки отключены в профиле")
                    else -> localized(R.string.voice_check_service_availability, "Проверьте доступность услуг")
                }
                if (detail != null) Text(detail,
                    if (ready) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                    style = t.bodyMedium)
                // Terms remain visible when the live reading is missing or in transition.
                if (sim.yandexSim && !ready) {
                    Text(localized(R.string.yandex_voice_short, "Яндекс Сим пока не поддерживает VoLTE и VoWiFi."),
                        Modifier.padding(top = if (detail == null) 0.dp else 6.dp).testTag("homeYandexTerms"), style = t.bodyMedium)
                }
                if (!checking && !resolving && journal != null && journal.id == sim.identity && line.slot == sim.slot) {
                    key(journal.id) { MobileRetry(line, journal) }
                }
                if (checkedAt != null) CheckTime(checkedAt,
                    name = if (rechecking) localized(R.string.update_last_check, "Последняя проверка").trimEnd() else null,
                    now = displayTime ?: checkClock(checkedAt))
            }
            val help = if (paused) androidx.compose.ui.res.stringResource(R.string.mobile_wait) + "\n\n" + IMS_HELP else IMS_HELP
            HelpButton(localized(R.string.voice_ims_registration, "Регистрация IMS"), help + "\n\n" +
                localized(R.string.voice_switch_help, "Переключатели показывают выбранные услуги, галочка — подтверждённую сеть звонков."))
            if (openHistory != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, history,
                Modifier.padding(end = 6.dp).size(20.dp))
        }
    }
}
