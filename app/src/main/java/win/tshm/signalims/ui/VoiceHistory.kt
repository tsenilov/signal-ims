package win.tshm.signalims.ui

import win.tshm.signalims.control.*
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.util.Date

internal enum class Route { VoLTE, VoWiFi, VoNR }
internal fun singleRoute(mask: Int) = when (mask) {
    1 -> Route.VoLTE
    2 -> Route.VoWiFi
    4 -> Route.VoNR
    else -> null
}

internal data class Transition(val from: Route, val to: Route, val at: Long, val duration: Long?,
                               val wifiConnectMs: Long? = null) {
    fun encode() = listOf(from.name, to.name, at, duration ?: -1).joinToString(",") +
        (wifiConnectMs?.let { ",$it" } ?: "")
    companion object {
        fun decode(raw: String): Transition? = runCatching {
            val parts = raw.split(',')
            require(parts.size in 4..5)
            val (from, to, at, elapsed) = parts
            val ms = elapsed.toLong()
            require(from != to && at.toLong() > 0 && (ms == -1L || ms in 1..90000))
            val wifi = parts.getOrNull(4)?.toLong()
            require(wifi == null || (to == Route.VoWiFi.name && ms > 0 && wifi in 1..90000))
            Transition(Route.valueOf(from), Route.valueOf(to), at.toLong(), ms.takeIf { it > 0 }, wifi)
        }.getOrNull()
    }
}

// One uninterrupted foreground session on one subscription. Do not infer the
// start time from the age of the previous registration or from a wall clock.
internal class RouteTracker {
    private var route: Route? = null
    private var phase: WifiPhase? = null
    private var started: Long? = null
    private var targetWifi: Boolean? = null

    // After losing both the debug connection and the listener, keep only the
    // last known direction. Never attribute the blind interval to the modem.
    private var interrupted = false
    fun gap() {
        interrupted = route != null
        started = null
        targetWifi = null
    }

    fun observe(network: WifiPhase?, voice: Int, registering: Boolean, now: Long, at: Long): Transition? {
        if (started?.let { now - it > 90_000L } == true) {
            started = null
            targetWifi = null
        }
        val old = route
        val before = phase
        phase = network
        val current = singleRoute(voice)
        if (old != null && before != null && network != null && before != network &&
            (network == WifiPhase.OFFLINE || network == WifiPhase.CHECKING)) {
            val toWifi = network == WifiPhase.CHECKING
            if (toWifi != (old == Route.VoWiFi)) {
                if (toWifi || started == null || targetWifi == true) started = now
                targetWifi = toWifi
            } else {
                started = null
                targetWifi = null
            }
        }
        if (old != null && registering && started == null) started = now
        if (current == null) return null
        route = current
        if (old == null) return null
        if (interrupted) {
            interrupted = false
            started = null
            targetWifi = null
            return if (old == current) null else Transition(old, current, at, null)
        }
        if (old == current) {
            if (targetWifi == null) started = null
            return null
        }
        val elapsed = started?.let { now - it }?.takeIf {
            it in 1..90000 && (targetWifi == null || targetWifi == (current == Route.VoWiFi))
        }
        started = null
        targetWifi = null
        return Transition(old, current, at, elapsed)
    }
}

internal fun List<Transition>.prepend(change: Transition) = (listOf(change) + this).take(10)

// Display only. Never feed this record to profile, capability or registration logic.
internal data class PastVoice(val at: Long, val mask: Int) {
    fun display(slot: Int, now: Long): LineState {
        val blank = LineState(slot, null, null, null, previousOnly = true)
        if (at <= 0L || at > now || mask !in -1..7) return blank
        if (now - at >= CACHE_MS) return blank.copy(checkedAt = at)
        return blank.copy(checkedAt = at, registered = mask >= 0, lteVoice = mask > 0 && mask and 1 != 0,
            wifiVoice = mask > 0 && mask and 2 != 0, nrVoice = mask > 0 && mask and 4 != 0)
    }
}

internal fun Long?.observedBy(now: Long): Long = this?.takeIf { it in 1L..now } ?: 0L

internal fun ImsFailure.sameAttempt(other: ImsFailure) =
    at == other.at && route == other.route && cause == other.cause

// 0.11.23 restored the saved rows on undo but left the clear timestamp in
// place. Allow only those exact rows through, without lowering the cutoff.
internal fun ImsFailure.survivesClear(cutoff: Long, saved: List<ImsFailure>) =
    at > cutoff || saved.any { sameAttempt(it) }

// A subscription list refresh can dispose the journal while the existing
// listener still owns the same callback. Keep only unresolved event IDs in
// process memory, keyed by the SIM's journal key. Access is on the UI thread.
private data class PendingVoice(val at: Long, val order: Long)
private val pendingVoice = mutableMapOf<String, PendingVoice>()

internal class VoiceJournal(context: android.content.Context, val id: Identity) {
    private val prefs = context.applicationContext.getSharedPreferences("voice_history_v1", 0)
    private val key = id.fileName
    var entries by mutableStateOf(prefs.getString(key, null)?.lineSequence()
        ?.mapNotNull { Transition.decode(it) }?.take(10)?.toList().orEmpty())
        private set
    private val failureKey = "failed_" + key
    private val clearedKey = "cleared_" + key
    var failures by mutableStateOf(prefs.getString(failureKey, null)?.lineSequence()
        ?.mapNotNull { ImsFailure.decode(it) }?.take(10)?.toList().orEmpty())
        private set
    var clearedAt by mutableLongStateOf(prefs.getLong(clearedKey, 0L).observedBy(System.currentTimeMillis()))
        private set
    private var priorCleared: Long? = null
    private var priorFailures = emptyList<ImsFailure>()
    private val lastKey = "voice_" + key
    var lastStatus by mutableStateOf(prefs.getString(lastKey, null)?.let {
        val stamp = it.substringBefore(',').toLongOrNull() ?: return@let null
        val mask = it.substringAfter(',').toIntOrNull() ?: return@let null
        PastVoice(stamp, mask)
    })
        private set
    private var priorStatus: PastVoice? = null
    // An unsequenced sample can only be refined within this journal instance.
    private var statusEvent = pendingVoice[key]?.takeIf {
        it.order > 0L && lastStatus == PastVoice(it.at, 0)
    }
    private var priorEvent: PendingVoice? = null

    private fun setEvent(event: PendingVoice?) {
        statusEvent = event
        if (event != null && event.order > 0L) pendingVoice[key] = event
        else pendingVoice.remove(key)
    }

    // Wi-Fi can replace lastStatus before the next launch. Keep only the
    // LTE timestamp for this SIM, never use it to infer a current bearer.
    private val successKey = "lte_success_" + key
    private var priorSuccess = 0L
    var lastLteSuccess by mutableLongStateOf(System.currentTimeMillis().let { now ->
        maxOf(prefs.getLong(successKey, 0L).observedBy(now),
            lastStatus?.takeIf { it.mask in 1..7 && it.mask and 1 != 0 }?.at.observedBy(now))
    })
        private set

    private fun rememberRecovery(success: Long, now: Long) {
        if (success <= clearedAt.observedBy(now) || success <= lastLteSuccess.observedBy(now) || success > now) return
        lastLteSuccess = success
        prefs.edit().putLong(successKey, success).apply()
    }

    fun recordNetwork(network: NetworkFindings) {
        network.lastLteSuccess?.let { rememberRecovery(it, System.currentTimeMillis()) }
        if (network.failures.isNotEmpty()) importFailures(network.failures)
    }

    // Only the recovery timestamp is needed for an unselected line. The
    // selected card's last status must still come from a full reading.
    fun rememberOtherLine(sample: OfflineReading) {
        if (sample.id != id || sample.snapshot.confirmedVoice != 1) return
        val now = System.currentTimeMillis()
        if (sample.at > lastStatus?.at.observedBy(now)) rememberRecovery(sample.at, now)
    }

    @JvmOverloads
    fun rememberStatus(at: Long, voice: Snapshot, order: Long = 0L) {
        val now = System.currentTimeMillis()
        if (at <= clearedAt.observedBy(now) || at > now || voice.registered == null) return
        val mask = if (voice.registered) voice.confirmedVoice else -1
        val previous = lastStatus?.at.observedBy(now)
        if (at < previous) {
            if (mask > 0 && mask and 1 != 0) rememberRecovery(at, now)
            return
        }
        // Android may identify LTE or NR after reporting cellular IMS. Only
        // refine an unknown route once, preserving the original event time.
        if (at == previous && (statusEvent != PendingVoice(at, order) || lastStatus?.mask != 0 ||
                (mask != 1 && mask != 4))) return
        if (mask > 0 && mask and 1 != 0 && at > lastLteSuccess.observedBy(now)) lastLteSuccess = at
        setEvent(if (mask == 0) PendingVoice(at, order) else null)
        lastStatus = PastVoice(at, mask)
        val edit = prefs.edit().putString(lastKey, "$at,$mask")
        if (lastLteSuccess.observedBy(now) > clearedAt.observedBy(now)) edit.putLong(successKey, lastLteSuccess)
        edit.apply()
    }

    // Keep confirmed failures separate from measured successful changes.
    // The watermark stops a new read of Android's rolling log undoing a clear.
    fun importFailures(incoming: List<ImsFailure>) {
        val now = System.currentTimeMillis()
        val cutoff = clearedAt.observedBy(now)
        val merged = (incoming.filter { it.at <= now && it.survivesClear(cutoff, failures) } + failures)
            .groupBy { it.at to it.route }.values.map { group ->
                group.firstOrNull { it.retryMs != null } ?: group.first()
            }.sortedByDescending { it.at }.take(10)
        if (merged != failures) {
            failures = merged
            persist()
        }
    }

    fun expireUndo() {
        priorFailures = emptyList()
        priorStatus = null
        priorEvent = null
        priorSuccess = 0L
        priorCleared = null
    }

    fun append(change: Transition) {
        entries = entries.prepend(change)
        persist()
    }
    fun undo(previous: List<Transition>) {
        val now = System.currentTimeMillis()
        clearedAt = (priorCleared ?: return).observedBy(now)
        entries = (entries + previous).take(10)
        failures = (failures + priorFailures).distinctBy { it.at to it.route }.take(10)
        val edit = prefs.edit().putLong(clearedKey, clearedAt)
        if (lastStatus == null) priorStatus?.takeIf { it.at in 1L..now }?.let {
            lastStatus = it
            setEvent(priorEvent)
            edit.putString(lastKey, "${it.at},${it.mask}")
        }
        lastLteSuccess = maxOf(lastLteSuccess.observedBy(now), priorSuccess.observedBy(now))
        if (lastLteSuccess > 0L) edit.putLong(successKey, lastLteSuccess)
        expireUndo()
        persist(edit)
    }
    private fun persist(editor: android.content.SharedPreferences.Editor? = null) {
        val edit = editor ?: prefs.edit()
        edit.putString(key, entries.joinToString("\n") { it.encode() })
            .putString(failureKey, failures.joinToString("\n") { it.encode() }).apply()
    }
    fun clear() {
        // Repeated clears share the current undo window. Preserve its original
        // boundary and any newer samples collected between button presses.
        val now = System.currentTimeMillis()
        if (priorCleared == null) priorCleared = clearedAt.observedBy(now)
        entries = emptyList()
        lastStatus?.takeIf { it.at in 1L..now }?.let {
            priorStatus = it
            priorEvent = statusEvent
        }
        setEvent(null)
        lastStatus = null
        priorSuccess = maxOf(priorSuccess.observedBy(now), lastLteSuccess.observedBy(now))
        lastLteSuccess = 0L
        priorFailures = (failures + priorFailures).take(10)
        failures = emptyList()
        clearedAt = now
        prefs.edit().remove(key).remove(lastKey).remove(failureKey).remove(successKey).putLong(clearedKey, now).apply()
    }
}

// All inputs run on the foreground main dispatcher. Use source timestamps,
// never the time of a recomposition. A new session cannot inherit a baseline.
internal class RouteSession(private val id: Identity, initial: WifiPhase?, private val since: Long,
                            private val save: (Transition) -> Unit) {
    private val tracker = RouteTracker()
    private var phase = initial
    private var lastOrder = 0L

    private var enabling: Long? = null
    private var connected: Long? = null
    private var connectionTime: Long? = null

    fun gap() {
        cancelConnection()
        tracker.gap()
    }

    fun connecting(now: Long) {
        if (enabling == null && now >= since) enabling = now
    }

    fun cancelConnection() {
        enabling = null
        connected = null
        connectionTime = null
    }

    fun network(next: WifiPhase, now: Long) {
        if (phase == next) return
        if (next == WifiPhase.CHECKING) {
            connected = now
            connectionTime = enabling?.let { now - it }?.takeIf { it in 1..90_000 }
            enabling = null
        } else if (next == WifiPhase.OFFLINE) cancelConnection()
        phase = next
        tracker.observe(next, 0, false, now, 0)
    }

    fun accepts(identity: Identity, order: Long, elapsed: Long) =
        identity == id && elapsed >= since && order > lastOrder

    fun otherLine(event: LiveIms, reading: OfflineReading, journal: VoiceJournal) {
        if (event.registered != true || event.voice != true || event.identity != journal.id ||
            reading.id != event.identity || reading.order != event.order || reading.at != event.observedAt ||
            reading.at !in 1L..System.currentTimeMillis() || reading.elapsed != event.elapsed ||
            !accepts(reading.id, reading.order, reading.elapsed)) return
        val voice = reading.snapshot.confirmedVoice
        if (voice == 0 || (voice == 1 && event.bearer != Bearer.CELL)) return
        sample(reading.id, reading.order, reading.elapsed, reading.at, voice, false)
        if (voice == 1) journal.rememberOtherLine(reading)
    }

    fun sample(identity: Identity, order: Long, elapsed: Long, at: Long, voice: Int, lost: Boolean) {
        if (!accepts(identity, order, elapsed)) return
        if (phase == WifiPhase.OFFLINE && voice and 2 != 0) return
        lastOrder = order
        val change = tracker.observe(phase, voice, lost, elapsed, at)
        if (change != null) {
            val wifiMs = connectionTime?.takeIf {
                change.to == Route.VoWiFi && change.duration != null && connected == elapsed - change.duration
            }
            save(change.copy(wifiConnectMs = wifiMs))
        }
        if (voice == 2 || change != null) cancelConnection()
    }
}

// Only compare observed IMS times. Older entries lack a Wi-Fi start time.
internal val Transition.totalMs: Long? get() = duration?.plus(wifiConnectMs ?: 0L)
internal data class RouteStats(val count: Int, val min: Long, val mean: Long, val max: Long)

internal fun List<Transition>.statistics(): Map<Pair<Route, Route>, RouteStats> =
    filter { it.duration != null }.groupBy { it.from to it.to }.mapValues { (_, rows) ->
        val times = rows.map { requireNotNull(it.duration) }
        RouteStats(times.size, times.min(), (times.sum() + times.size / 2) / times.size, times.max())
    }.toSortedMap(compareBy({ it.first.ordinal }, { it.second.ordinal }))

@Composable
internal fun DetailPage(title: String, back: () -> Unit, action: @Composable () -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = back)
    val t = MaterialTheme.typography
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, modifier = Modifier.testTag("detailBack")) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, localized(R.string.demo_back, "Назад"))
            }
            Text(title, style = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f)
                t.titleMedium else t.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
            action()
        }
        Column(Modifier.weight(1f).fillMaxWidth().testTag("detailBody").verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = body)
    }
}

@Composable
internal fun SettingsGroup(label: String, body: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    Text(label, style = MaterialTheme.typography.titleSmall, color = c.primary,
        modifier = Modifier.padding(start = 12.dp, top = 8.dp).semantics { heading() })
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = c.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), content = body)
    }
}

private fun direction(from: Route, to: Route) = "\u2066$from → $to\u2069"

@Composable
internal fun HistoryPage(journal: VoiceJournal, sim: String, diagnose: (() -> Unit)? = null, back: () -> Unit) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val entries = journal.entries
    val summaries = remember(entries) { entries.statistics() }
    val max = remember(entries) { entries.maxOfOrNull { it.totalMs ?: 0L }?.coerceAtLeast(1L) ?: 1L }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, tween(360)) }
    var removed by remember(journal) { mutableStateOf<List<Transition>?>(null) }
    DisposableEffect(journal) {
        onDispose { journal.expireUndo() }
    }
    val accessibility = androidx.compose.ui.platform.LocalAccessibilityManager.current
    LaunchedEffect(journal, removed, journal.clearedAt, accessibility) {
        if (removed != null) {
            val timeout = accessibility?.calculateRecommendedTimeoutMillis(
                originalTimeoutMillis = 8000L, containsText = true, containsControls = true
            ) ?: 8000L
            kotlinx.coroutines.delay(timeout)
            journal.expireUndo()
            removed = null
        }
    }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val skeleton = if (android.text.format.DateFormat.is24HourFormat(context)) "Hms" else "hms"
    val clock = remember(locale, skeleton) {
        java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton), locale)
    }
    val date = remember(locale) { android.text.format.DateFormat.getDateFormat(context) }
    fun duration(ms: Long?): String {
        if (ms == null) return "—"
        val value = String.format(locale, "%.1f", ms / 1000.0)
        return localized(R.string.history_duration, "$value с", value)
    }
    DetailPage(localized(R.string.history_title, "История переключений"), back) {
        Text(sim, style = t.titleMedium, modifier = Modifier.padding(start = 12.dp), color = c.onSurfaceVariant)
        if (summaries.isNotEmpty()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp),
                color = c.primaryContainer, contentColor = c.onPrimaryContainer) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(localized(R.string.history_average, "Среднее время"), style = t.labelLarge)
                    summaries.forEach { (pair, stats) ->
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) {},
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(direction(pair.first, pair.second), Modifier.weight(1f), style = t.titleMedium)
                            Text("×" + stats.count, Modifier.padding(horizontal = 10.dp), style = t.labelMedium)
                            Text(duration(stats.mean), style = t.titleLarge)
                        }
                        if (stats.count > 1) {
                            Text(localized(R.string.history_range, "Мин. ${duration(stats.min)} · Макс. ${duration(stats.max)}",
                                duration(stats.min), duration(stats.max)), style = t.bodySmall)
                        }
                    }
                }
            }
        }
        if (summaries.isNotEmpty()) Text(localized(R.string.history_hint, "Среднее по IMS. Полосы включают время подключения Wi-Fi, если оно известно."),
            style = t.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp))
        if (removed != null) {
            TextButton(onClick = {
                removed?.let(journal::undo)
                removed = null
            }, modifier = Modifier.testTag("undoHistory")) {
                Text(localized(R.string.history_undo, "Отменить очистку"))
            }
        }
        if (journal.failures.isNotEmpty()) {
            SettingsGroup(androidx.compose.ui.res.stringResource(R.string.failed_setups)) {
                journal.failures.forEachIndexed { index, failure ->
                    if (index != 0) HorizontalDivider(color = c.outlineVariant)
                    FailureRow(failure)
                }
            }
        }
        if (entries.isEmpty() && journal.failures.isEmpty()) {
            Text(localized(R.string.history_empty, "Переходов пока нет"), style = t.bodyLarge,
                modifier = Modifier.padding(12.dp))
            if (diagnose != null && removed == null) {
                Text(androidx.compose.ui.res.stringResource(R.string.history_no_attempts),
                    style = t.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp))
                DiagnoseButton(true, diagnose)
            }
        } else {
            if (entries.isNotEmpty()) SettingsGroup(localized(R.string.history_recent, "Последние переходы")) {
                entries.forEachIndexed { index, change ->
                    if (index != 0) HorizontalDivider(color = c.outlineVariant)
                    Column(Modifier.padding(vertical = 12.dp).semantics(mergeDescendants = true) {}) {
                        val stamp = remember(date, clock, change.at) {
                            val at = Date(change.at)
                            date.format(at) + " · " + clock.format(at)
                        }
                        val tone = if (change.to == Route.VoWiFi) c.primary else c.tertiary
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(direction(change.from, change.to), style = t.titleSmall)
                                Text(stamp, style = t.bodySmall,
                                    color = c.onSurfaceVariant)
                            }
                            val total = duration(change.totalMs)
                            Text(if (change.wifiConnectMs != null) localized(R.string.history_total, "Всего $total", total)
                                else total, style = t.titleMedium, color = tone)
                        }
                        val wifiMs = change.wifiConnectMs ?: 0L
                        val wifiTone = c.tertiary
                        if (wifiMs > 0) {
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text("Wi-Fi " + duration(wifiMs), style = t.labelMedium, color = wifiTone)
                                Text("IMS " + duration(change.duration), style = t.labelMedium, color = tone)
                            }
                        }
                        change.totalMs?.let { ms ->
                            val shape = RoundedCornerShape(4.dp)
                            Box(Modifier.padding(top = 9.dp).fillMaxWidth().height(6.dp)
                                .background(tone.copy(alpha = .12f), shape).drawBehind {
                                    val width = size.width * (ms.toFloat() / max) * progress.value
                                    val rtl = layoutDirection == LayoutDirection.Rtl
                                    val split = width * wifiMs / ms
                                    val gap = minOf(2.dp.toPx(), split / 3, (width - split) / 3)
                                    val radius = CornerRadius(size.height / 2)
                                    if (split > 0f) drawRoundRect(wifiTone,
                                        Offset(if (rtl) size.width - split + gap else 0f, 0f),
                                        Size(split - gap, size.height), radius)
                                    drawRoundRect(tone, Offset(if (rtl) size.width - width else split, 0f),
                                        Size(width - split, size.height), radius)
                                })
                        }
                    }
                }
            }
        }
        if (entries.isNotEmpty() || journal.failures.isNotEmpty() || journal.lastStatus != null || journal.lastLteSuccess > 0L) {
            TextButton(onClick = {
                removed = (journal.entries + removed.orEmpty()).take(10)
                journal.clear()
            }, modifier = Modifier.testTag("clearHistory")) {
                Text(localized(R.string.history_clear, "Очистить историю"))
            }
        }
    }
}
