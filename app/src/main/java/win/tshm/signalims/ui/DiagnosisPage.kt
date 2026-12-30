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
import android.os.SystemClock
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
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
    issue == DiagnosticIssue.NO_RESPONSE -> localized(R.string.diagnosis_no_response, "Ответ Android не получен. Отказ оператора не подтверждён.")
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
    if (issue == DiagnosticIssue.OFFLINE) {
        if (offlineIdentity != id || !line.offlineLive) return this
        // Android can report the voice network type after registration. Only
        // fill a missing mobile route for the original callback, never re-age it.
        if (line.voiceOrder == order && voice?.registered == true) {
            if (order <= 0L || order != offlineEventOrder || line.checkedAt != at ||
                voice.confirmedVoice != 0 || voice.lteVoice != null || voice.nrVoice != null ||
                line.voiceSnapshot().confirmedVoice !in setOf(1, 4)) return this
            return copy(voice = voice.copy(lteVoice = line.lteVoice, nrVoice = line.nrVoice))
        }
    }
    // A framework event first hides the old route. Its verified reading arrives
    // with the same sequence number and may fill that gap exactly once.
    if (line.voiceOrder == order && (order <= 0L || voice?.registered != null || line.registered == null))
        return this
    return copy(previousOnly = line.previousOnly, voice = if (issue == DiagnosticIssue.OFFLINE)
        line.voiceSnapshot().copy(volte = null, vowifi = null) else line.voiceSnapshot(), at = line.checkedAt ?: at, order = line.voiceOrder,
        offlineEventOrder = if (issue == DiagnosticIssue.OFFLINE && line.offlineLive) line.voiceOrder else 0L,
        network = if (line.registered == false && issue == null)
            line.findings.forCalls((allowed ?: 0) and Settings(volte == true, vowifi == true).bits)
            else network.historyOnly())
}

// A handover can deliver a validated mobile route without any settings
// read. Do not copy the online switches, previous bearer or service flags.
internal fun LineState.offlineDiagnosis(id: Identity): Diagnosis? {
    if (slot != id.slot || !offlineLive || registered == null || checkedAt == null) return null
    return Diagnosis(null, null, null, voiceSnapshot().copy(volte = null, vowifi = null), autoRestore, autoPaused,
        at = checkedAt, order = voiceOrder, issue = DiagnosticIssue.OFFLINE,
        offlineEventOrder = voiceOrder, offlineIdentity = id, previousOnly = previousOnly, settingsAt = 0L)
}

// Legacy registration queries have no callback order. A delayed callback
// cannot replace a newer event simply because its wall clock was later.
internal fun Diagnosis.newerOfflineThan(existing: Diagnosis?) = existing == null ||
    (at > existing.at && (order == 0L || order > existing.order))

internal fun Diagnosis.canReplace(existing: Diagnosis?, rejectedOrder: Long): Boolean =
    order > rejectedOrder && (existing == null || order > existing.order ||
        (order == existing.order && settingsAt >= existing.settingsAt &&
            (settingsAt > existing.settingsAt || previousOnly != existing.previousOnly ||
                existing.voice?.registered == null && voice?.registered != null)))

internal fun refreshWait(stamp: Long?, now: Long): Long {
    val age = now - (stamp ?: return 0L)
    return if (age in 0L until 10_000L) 10_000L - age else 0L
}

// An expired radio buffer may omit a known delay. Do not revive cleared
// events or transfer the delay to another failure.
internal fun NetworkFindings.withSavedDelays(saved: List<ImsFailure>) = copy(failures = failures.map { event ->
    if (event.retryMs != null) event else saved.firstOrNull {
        it.sameAttempt(event) && it.retryMs != null
    } ?: event
})

// A shorter registry read must not revive an older attempt in diagnostics,
// the SIM card or the message to the carrier. Keep the journal itself intact.
internal fun NetworkFindings.forMobileDisplay(saved: List<ImsFailure>, recoveredAt: Long, now: Long,
                                               clearedAt: Long = 0L): NetworkFindings {
    val cutoff = clearedAt.observedBy(now)
    val newest = saved.filter { it.route in mobileAttempts && it.at <= now }.maxOfOrNull { it.at } ?: 0L
    val success = maxOf(lastLteSuccess.observedBy(now), recoveredAt.observedBy(now))
    return copy(lastLteSuccess = success.takeIf { it > 0L }, failures = failures.filter {
        it.route !in mobileAttempts || (it.at >= newest && it.survivesClear(cutoff, saved))
    }).withSavedDelays(saved)
}

// Include the time spent waiting for the UI thread. On the exact deadline
// a late answer loses even if Android dispatches it ahead of the timer.
internal fun diagnosisOnTime(start: Long, now: Long) = now - start in 0L until DIAGNOSIS_TIMEOUT_MS

// Keep the socket worker outside the timeout so a blocked shell cannot delay
// either UI deadline. Both phases share one budget and one foreground session.
internal suspend fun CoroutineScope.readDiagnosis(
    start: Long, now: () -> Long, read: suspend ((Diagnosis) -> Unit) -> Diagnosis?,
    show: (Diagnosis?, Boolean) -> Unit, history: (Diagnosis) -> Unit
): Boolean {
    val early = CompletableDeferred<Diagnosis>()
    val worker = async { read { early.complete(it) } }
    var delivered = false
    try {
        withTimeoutOrNull(DIAGNOSIS_TIMEOUT_MS) {
            val first = select<Diagnosis?> {
                early.onAwait { it }
                worker.onAwait { it }
            }
            ensureActive()
            if (!diagnosisOnTime(start, now())) return@withTimeoutOrNull
            val pending = early.isCompleted && first != null
            show(first, pending)
            delivered = true
            if (pending) {
                val complete = worker.await()
                ensureActive()
                if (diagnosisOnTime(start, now()) && complete != null && complete.issue == null &&
                    complete.order == first.order && complete.settingsAt == first.settingsAt)
                    history(complete)
            }
        }
        ensureActive()
        return delivered
    } finally {
        worker.cancel()
    }
}

private data class DiagnosisTiming(val started: Long, val finished: Long)

// Retain the time and cache boundary, never the old bearer or settings.
internal data class MissedRead(val timedOut: Boolean, val lastAt: Long?, val order: Long)

// Opening the page authorizes one initial check. Switching tabs only consults local data.
internal class DiagnosisNavigation {
    var visible by mutableStateOf(false)
        private set
    private var requested: Identity? = null
    private val codes = mutableMapOf<Identity, MutableState<Boolean>>()
    fun codesFor(id: Identity) = codes.getOrPut(id) { mutableStateOf(false) }
    private val missed = mutableStateMapOf<Identity, MissedRead>()
    fun failure(id: Identity) = missed[id]
    fun recovered(id: Identity) { missed.remove(id) }
    fun reject(id: Identity, timedOut: Boolean, current: Diagnosis?, line: LineState?, order: Long) {
        val previous = missed[id]
        val row = line?.takeIf { it.slot == id.slot }
        val at = listOfNotNull(previous?.lastAt, row?.checkedAt,
            current?.takeIf { it.voice?.registered != null }?.at).filter { it > 0L }.maxOrNull()
        missed[id] = MissedRead(timedOut, at,
            maxOf(previous?.order ?: 0L, current?.order ?: 0L, row?.voiceOrder ?: 0L, order))
    }
    fun open(id: Identity?) {
        if (id == null) codes.clear()
        requested = id
        visible = id != null
    }
    fun requestedFor(id: Identity) = requested == id
    fun consume() { requested = null }
    fun close() = open(null)
}

@Composable
internal fun DiagnosisPage(name: String, id: Identity, controller: ImsController, online: Boolean,
                          line: LineState?, nr: NrPolicy = NrPolicy.Unknown, isYandex: Boolean = false, sim: SimSummary? = null, journal: VoiceJournal? = null,
                          navigation: DiagnosisNavigation,
                          read: (suspend (Identity, Boolean, Boolean) -> Diagnosis?)? = null,
                          back: () -> Unit) {
    val checkOnOpen = remember(id) { navigation.requestedFor(id) }
    SideEffect { navigation.consume() }
    val owner = LocalLifecycleOwner.current
    val control by controller.state.collectAsStateWithLifecycle()
    var attempt by remember(id, online, owner) { mutableIntStateOf(0) }
    var opened by remember(id, owner) { mutableStateOf(!checkOnOpen) }
    val latestLine by rememberUpdatedState(line)
    val failure = navigation.failure(id)
    fun recent(): Diagnosis? {
        val missed = navigation.failure(id)
        return if (online) controller.cachedDiagnosis(id, latestLine)?.takeIf { it.order > (missed?.order ?: -1L) }
        else latestLine?.offlineDiagnosis(id)?.takeIf { missed == null ||
            (it.order > missed.order && it.at > (missed.lastAt ?: 0L)) }
    }
    var result by remember(id, online, owner) { mutableStateOf(recent()) }
    var loading by remember(id, online, owner, attempt) { mutableStateOf(attempt > 0 || (!opened && result == null)) }
    var historyOrder by remember(id, online, owner, attempt) { mutableStateOf<Long?>(null) }
    var timing by remember(id, online, owner, attempt) { mutableStateOf<DiagnosisTiming?>(null) }
    // A vendor shell may be blocked in socket I/O beyond the coroutine deadline.
    // Invalidate any superseded reading even if the request eventually returns.
    fun reject(timedOut: Boolean, report: Diagnosis? = null) {
        val order = controller.state.value.lines[id.subId]?.voiceOrder ?: 0L
        val fallback = report?.takeIf { it.voice?.registered != null }
        navigation.reject(id, timedOut, fallback ?: result, latestLine, maxOf(order, report?.order ?: 0L))
        // A separate verified framework event can still supply the voice route.
        result = fallback
    }
    // Only opening diagnostics or explicitly pressing Refresh can request a
    // read. A resume or handover may adopt a controller update, never replay it.
    LaunchedEffect(owner, id, online, attempt) {
        var request = !opened || attempt > 0
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!request) {
                val candidate = recent()
                result = when {
                    candidate == null -> result?.copy(previousOnly = true)
                    online -> candidate.takeIf { it.order >= (result?.order ?: 0L) } ?: result?.copy(previousOnly = true)
                    candidate.newerOfflineThan(result) -> candidate
                    else -> result?.withVoice(id, latestLine)
                }
                loading = false
                return@repeatOnLifecycle
            }
            opened = true
            request = false
            if (attempt == 0) result = recent()
            loading = attempt > 0 || result == null
            if (loading) {
                val started = SystemClock.elapsedRealtime()
                try {
                    val delivered = readDiagnosis(started, SystemClock::elapsedRealtime, { publish ->
                        if (read == null) controller.diagnose(id, online, attempt == 0, publish)
                        else read(id, online, attempt == 0)
                    }, show = { report, pending ->
                        if (report == null || report.issue == DiagnosticIssue.NO_RESPONSE)
                            reject(timedOut = false, report = report)
                        else {
                            navigation.recovered(id)
                            result = report
                            if (pending) historyOrder = report.order
                        }
                        loading = false
                        timing = DiagnosisTiming(started, SystemClock.elapsedRealtime())
                    }, history = { complete ->
                        // Never overwrite a newer route, capabilities or reading time.
                        val current = result
                        if (current != null && current.order == complete.order &&
                            current.settingsAt == complete.settingsAt && !current.previousOnly)
                            result = current.copy(network = complete.network)
                    })
                    if (!delivered) {
                        reject(timedOut = true)
                        timing = DiagnosisTiming(started, SystemClock.elapsedRealtime())
                    }
                } finally {
                    historyOrder = null
                    loading = false
                }
            }
        }
    }
    LaunchedEffect(timing, owner) {
        val sample = timing ?: return@LaunchedEffect
        withFrameNanos { }
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            val shownAt = SystemClock.elapsedRealtime()
            android.util.Log.d("SignalTiming", "diagnosisReadMs=${sample.finished - sample.started} displayMs=${shownAt - sample.finished}")
        }
    }
    // Resume verification may finish without changing the displayed line.
    LaunchedEffect(id, online, line, control, loading) {
        if (!loading) {
            val current = result
            val newer = recent()?.takeIf {
                if (online) it.canReplace(current, navigation.failure(id)?.order ?: -1L)
                else it.newerOfflineThan(current)
            }
            result = (newer ?: current)?.withVoice(id, line)
            if (result != null && result?.issue != DiagnosticIssue.NO_RESPONSE) navigation.recovered(id)
        }
    }
    val event by ImsEvents.latest.collectAsStateWithLifecycle()
    val shown = result?.withVoice(id, line)?.withServices(id, event)
    val history = journal?.takeIf { it.id == id }
    // A valid diagnostic read can complete without replacing the editor row.
    LaunchedEffect(history, result?.network) {
        result?.network?.let { history?.recordNetwork(it) }
    }
    val enriched = shown?.let { it.copy(network = it.network.forMobileDisplay(
        history?.failures.orEmpty(), history?.lastLteSuccess ?: 0L, System.currentTimeMillis(), history?.clearedAt ?: 0L)) }
    val stamp = enriched?.takeIf { online && it.issue == null && !it.previousOnly && it.voice?.registered != null }?.settingsAt
    var cooldown by remember(id, stamp) { mutableStateOf(refreshWait(stamp, System.currentTimeMillis()) > 0) }
    LaunchedEffect(id, stamp) {
        kotlinx.coroutines.delay(refreshWait(stamp, System.currentTimeMillis()))
        cooldown = false
    }
    DiagnosisScreen(name, loading, enriched, back, nr, isYandex, id.subId, sim, cooldown,
        historyPending = historyOrder != null && historyOrder == enriched?.order,
        codes = navigation.codesFor(id), restoreId = id,
        cacheOnly = !checkOnOpen && attempt == 0,
        failure = failure.takeIf { enriched == null || enriched.issue == DiagnosticIssue.NO_RESPONSE }) { attempt++ }
}

@Composable
internal fun DiagnosisScreen(name: String, loading: Boolean, result: Diagnosis?,
                             back: () -> Unit, nr: NrPolicy = NrPolicy.Unknown, isYandex: Boolean = false,
                             subId: Int = -1, sim: SimSummary? = null, cooldown: Boolean = false, cacheOnly: Boolean = false,
                             failure: MissedRead? = null, historyPending: Boolean = false,
                             codes: MutableState<Boolean> = remember(subId) { mutableStateOf(false) },
                             restoreId: Identity? = null, refresh: () -> Unit) {
    val again = localized(R.string.diagnosis_refresh, "Проверить заново")
    val checking = localized(R.string.voice_checking_registration, "Проверяем регистрацию…")
    val lineName = listOfNotNull(name, sim?.location).joinToString(" · ")
    DetailPage(title, back, action = {
        IconButton(onClick = refresh, enabled = !loading && !cooldown,
            modifier = Modifier.size(48.dp).testTag("repeatCheck").semantics {
                contentDescription = again
                if (loading) stateDescription = checking
                else if (cooldown) stateDescription = localized(R.string.diagnosis_just_now, "только что")
            }) {
            if (loading) CircularProgressIndicator(Modifier.size(20.dp).testTag("checkingDiagnosis"),
                strokeWidth = 2.dp)
            else Icon(Icons.Rounded.Refresh, null)
        }
    }) {
        if (result == null) Text(lineName, style = MaterialTheme.typography.titleMedium)
        if (loading) Text(checking, Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
        })
        if (failure != null) {
            if (result == null && failure.lastAt != null)
                CheckTime(failure.lastAt, stringResource(R.string.diagnosis_last_confirmed))
            if (!loading) {
                Text(stringResource(if (failure.timedOut) R.string.diagnosis_timeout else R.string.diagnosis_no_response),
                    Modifier.testTag("readFailure").semantics { liveRegion = LiveRegionMode.Polite })
                FilledTonalButton(onClick = refresh, modifier = Modifier.fillMaxWidth().testTag("retryRead")) {
                    Text(stringResource(R.string.diagnosis_retry_read))
                }
            }
        }
        if (result != null) DiagnosisResults(lineName, result, nr, loading, isYandex, subId, sim, historyPending, codes)
        else if (!loading && failure == null) Text(stringResource(if (cacheOnly) R.string.no_fresh_result
            else R.string.device_android_could_not_query_ims_refresh))
        if (restoreId != null) key(restoreId) { RestoreHistory(restoreId) }
    }
}

// A newer voice event can borrow settings, never a prior network cause or retry.
internal fun Diagnosis.hasPreviousHistory(now: Long): Boolean {
    val stamp = network.historyAt ?: return false
    return stamp !in at..now || now - stamp > FRESH_MS
}

@Composable
private fun DiagnosisResults(name: String, source: Diagnosis, nr: NrPolicy, loading: Boolean, isYandex: Boolean,
                             subId: Int, sim: SimSummary?, historyPending: Boolean, codes: MutableState<Boolean>) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val unknown = localized(R.string.editor_unknown, "Нет данных")
    val now = checkClock(source.at, source.settingsAt, source.network.historyAt)
    val previousHistory = source.hasPreviousHistory(now)
    val report = if (!previousHistory) source else source.copy(network = NetworkFindings(
        historyAt = source.network.historyAt, historyUnavailable = source.network.historyUnavailable))
    val voiceAge = readingAge(now - report.at, report.previousOnly)
    val settingsAge = readingAge(now - report.settingsAt, report.previousOnly)
    val historical = voiceAge != ReadingAge.CURRENT
    val expired = voiceAge == ReadingAge.EXPIRED
    val current = !historical && settingsAge == ReadingAge.CURRENT
    val previous = localized(R.string.update_last_check, "Последняя проверка").trimEnd()
    val stale = localized(R.string.no_fresh_result, "Нет свежих данных")
    val active = report.voice?.takeIf { !expired && it.confirmedVoice != 0 }?.voiceTitle().orEmpty()
    val neutral = historical || active.isEmpty()
    val registered = report.voice?.registered.takeUnless { expired }
    val restricted = isYandex && registered == false && !historical
    val noAccess = report.issue == DiagnosticIssue.ACCESS
    val status = if (expired) stale else when (registered) {
        true -> localized(R.string.voice_ims_registered, "IMS зарегистрирован")
        false -> localized(R.string.voice_ims_not_registered, "Нет регистрации IMS")
        null -> if (noAccess) localized(R.string.voice_unconfirmed, "Голос не подтверждён")
            else localized(R.string.boot_ims_unknown, "IMS · Нет данных")
    }
    Surface(Modifier.fillMaxWidth().testTag("diagnosisResult"), shape = RoundedCornerShape(24.dp),
        color = if (neutral) c.surfaceContainerHigh else c.primaryContainer,
        contentColor = if (neutral) c.onSurface else c.onPrimaryContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (historical || loading) Text(previous, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = t.labelLarge)
            CheckTime(report.at, name, now, precise = true)
            Text(active.ifEmpty { status }, Modifier.testTag("diagnosisVoice").semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            }, style = t.headlineSmall)
            if (registered == true) Text(if (active.isEmpty())
                localized(R.string.voice_unconfirmed, "Голос не подтверждён") else status, style = t.bodyMedium)
            if (restricted) Text(androidx.compose.ui.res.stringResource(R.string.yandex_note), style = t.bodyMedium)
            if (!historyPending && !previousHistory && !report.network.historyUnavailable &&
                report.canContactCarrier() && (current || report.network.any))
                NetworkReasons(report.network, historical, now, detailsOnly = restricted, codes = codes)
            val readIssue = report.issue != null && report.issue != DiagnosticIssue.OFFLINE &&
                report.issue != DiagnosticIssue.NO_RESPONSE
            if (readIssue && !historical || current && !restricted)
                report.advice()?.let { Text(it, style = t.bodyMedium) }
            if (!restricted && current && report.canContactCarrier()) SupportButton(report, loading || historyPending)
        }
    }
    if (report.issue == DiagnosticIssue.NO_RESPONSE) return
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
    // Keep the published restriction separate from measured network errors.
    // Other carriers' public offers follow all the actual phone readings.
    @Composable fun directory() {
        val entry = directoryDefault(sim?.operator) ?: return
        SettingsGroup(localized(R.string.directory_title, "Справочник операторов") + " · " + name) {
            OfferSummary(entry, noteShown = restricted || registered == true)
            if (entry.note in listOf(R.string.offer_moscow, R.string.offer_beeline, R.string.offer_abroad))
                Text(androidx.compose.ui.res.stringResource(requireNotNull(entry.note)), style = t.bodySmall)
            if (entry.note == R.string.yandex_note) YandexTerms()
            else CarrierDirectory(requireNotNull(sim), details = true)
        }
    }
    val historyAt = report.network.historyAt
    if (historyPending || report.network.historyUnavailable || historyAt != null) {
        val label = stringResource(R.string.diagnosis_network_history)
        val stamp = historyAt?.takeIf { it in 1L..now }?.let { sampleTime(it) }
        val state = when {
            historyPending -> "…"
            report.network.historyUnavailable -> listOfNotNull(stringResource(R.string.history_unavailable),
                stamp?.let { stringResource(R.string.history_previous, it) }).joinToString(" · ")
            stamp == null -> stale
            historical || previousHistory ->
                stringResource(R.string.history_previous, stamp)
            !report.network.any && report.network.failures.isEmpty() ->
                stringResource(R.string.diagnosis_history_empty) + " · " + stamp
            else -> stamp
        }
        Text("$label · $state", Modifier.padding(horizontal = 12.dp).testTag("diagnosisHistory")
            .semantics { liveRegion = LiveRegionMode.Polite },
            style = t.labelMedium, color = c.onSurfaceVariant)
    }
    if (isYandex) directory()
    if (report.issue == null) MobileEvidence(report, now, current) {
        if (current && report.partialFailure(now) != null) SupportButton(report, loading || historyPending)
    }
    fun answer(value: Boolean?) = when (value) {
        true -> localized(R.string.cap_yes, "Да")
        false -> localized(R.string.cap_no, "Нет")
        null -> unknown
    }
    val measured = sampleTime(report.at)
    val showServices = !noAccess || registered == false || registered == true && report.services != ImsServices()
    if ((!historical || registered == true) && showServices) SettingsGroup(
        if (historical) "IMS · $previous · $measured" else "IMS · $measured"
    ) {
        if (restricted) {
            Text(stringResource(R.string.cap_sms) + " / " + stringResource(R.string.cap_video) + " · " + unknown,
                style = t.bodyMedium)
        } else if (registered == false) {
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
    if (settingsAge != ReadingAge.CURRENT || report.settingsAt != report.at) {
        val label = androidx.compose.ui.res.stringResource(R.string.diagnosis_settings_time)
        val stamp = if (settingsAge == ReadingAge.EXPIRED) stale else sampleTime(report.settingsAt)
        Text("$label · $stamp", Modifier.padding(start = 12.dp, top = 8.dp).semantics {
            heading()
            liveRegion = LiveRegionMode.Polite
        }, style = t.titleMedium, color = c.onSurfaceVariant)
    }
    if (report.issue == DiagnosticIssue.OFFLINE && settingsAge == ReadingAge.EXPIRED) {
        Text(androidx.compose.ui.res.stringResource(R.string.diagnose_partial),
            Modifier.padding(horizontal = 12.dp), style = t.bodyMedium, color = c.onSurfaceVariant)
    }
    if (settingsAge != ReadingAge.EXPIRED) {
        if (!noAccess || report.allowed != null) SettingsGroup(localized(R.string.profile_sim, "Профиль SIM")) {
            item("VoLTE", flag(report.allowed?.let { it and 1 != 0 }), Option.LTE.explanation)
            HorizontalDivider(color = c.outlineVariant)
            item("VoWiFi", flag(report.allowed?.let { it and 2 != 0 }), Option.WIFI.explanation)
        }
        if (!noAccess) SettingsGroup(localized(R.string.editor_android_sim_settings, "Настройки SIM в Android")) {
            item("VoLTE", flag(report.volte), Option.LTE.explanation + "\n\n" + IMS_HELP)
            HorizontalDivider(color = c.outlineVariant)
            item("VoWiFi", flag(report.vowifi), Option.WIFI.explanation + "\n\n" + IMS_HELP)
        }
        if (subId >= 0 && !noAccess) CallingPreference(subId, report.modes.home, report.modes.roaming)
        val mode = report.nrMode ?: nr
        if (!noAccess || mode != NrPolicy.Unknown) NrPolicyGroup(mode)
        SettingsGroup(localized(R.string.boot_after_restart, "После перезагрузки")) {
            item(localized(R.string.restore_apply_automatically, "Применять автоматически"), flag(report.restore), AUTO_HELP)
        }
    }
    if (!isYandex) directory()
}

@Composable
private fun SupportButton(report: Diagnosis, loading: Boolean) {
    val context = LocalContext.current
    var feedback by remember(report) { mutableStateOf<Int?>(null) }
    LaunchedEffect(feedback) {
        if (feedback != null) {
            kotlinx.coroutines.delay(2400)
            feedback = null
        }
    }
    FilledTonalButton(onClick = {
        feedback = try {
            val copied = report.copySupport(System.currentTimeMillis()) { text ->
                val clip = ClipData.newPlainText("signal-ims", text)
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                requireNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
            }
            if (copied) R.string.copied_ims else R.string.no_fresh_result
        } catch (_: RuntimeException) {
            R.string.support_copy_failed
        }
    }, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("copySupport").semantics {
        liveRegion = LiveRegionMode.Polite
    }) {
        Text(androidx.compose.ui.res.stringResource(feedback ?: R.string.copy_ims),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

// Keep the current registration separate from failures retained in Android’s history.
@Composable
private fun NetworkReasons(findings: NetworkFindings, historical: Boolean, now: Long, detailsOnly: Boolean, codes: MutableState<Boolean>) {
    val t = MaterialTheme.typography
    if (!findings.any && (detailsOnly || findings.recentLteFailures(now).isNotEmpty())) return
    if (!findings.any) {
        Text(localized(R.string.no_voice_reason, "Android не сообщил причину."), style = t.bodyMedium)
        return
    }
    val oldLte = staleFinding(findings.lteAt) || isOldFinding(findings.lteAt, now)
    val oldWifi = staleFinding(findings.wifiAt) || isOldFinding(findings.wifiAt, now)
    var expanded by codes
    if (!detailsOnly || expanded) NetworkExplanation(findings, historical, oldLte, oldWifi)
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

@Composable
private fun NetworkExplanation(findings: NetworkFindings, historical: Boolean, oldLte: Boolean, oldWifi: Boolean) {
    val t = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    if (findings.noLteVoice) {
        if (oldLte || historical) {
            Text(localized(R.string.diagnosis_last_lte, "Последняя проверка VoLTE") +
                " · " + findingLabel(findings.lteAt, oldLte), style = t.labelMedium, color = c.onSurfaceVariant)
            Text(localized(R.string.diagnosis_lte_past, "Во время этой проверки VoLTE был недоступен."), style = t.bodyMedium)
        } else Text(localized(R.string.no_voice_lte, "VoLTE недоступен в текущей сети."), style = t.bodyMedium)
    }
    if (findings.wifiUnknown) {
        val label = localized(R.string.diagnosis_last_wifi, "Последний отказ VoWiFi")
        val stamp = findingLabel(findings.wifiAt, oldWifi)
        Text(if (stamp.isBlank()) label else "$label · $stamp", style = t.labelMedium, color = c.onSurfaceVariant)
        Text(localized(R.string.no_voice_wifi, "При подключении VoWiFi сеть не распознала абонента."), style = t.bodyMedium)
    }
}
