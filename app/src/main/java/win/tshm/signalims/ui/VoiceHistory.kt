package win.tshm.signalims.ui

import win.tshm.signalims.control.*
import androidx.activity.compose.BackHandler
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

internal data class Transition(val from: Route, val to: Route, val at: Long, val duration: Long?) {
    fun encode() = listOf(from.name, to.name, at, duration ?: -1).joinToString(",")
    companion object {
        fun decode(raw: String): Transition? = runCatching {
            val parts = raw.split(',')
            require(parts.size == 4)
            val (from, to, at, elapsed) = parts
            val ms = elapsed.toLong()
            require(from != to && at.toLong() > 0 && (ms == -1L || ms in 1..90000))
            Transition(Route.valueOf(from), Route.valueOf(to), at.toLong(), ms.takeIf { it > 0 })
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
                if (started == null || (targetWifi != null && targetWifi != toWifi)) started = now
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

internal class VoiceJournal(context: android.content.Context, id: Identity) {
    private val prefs = context.applicationContext.getSharedPreferences("voice_history_v1", 0)
    private val key = id.fileName
    var entries by mutableStateOf(prefs.getString(key, null)?.lineSequence()
        ?.mapNotNull { Transition.decode(it) }?.take(10)?.toList().orEmpty())
        private set
    fun append(change: Transition) {
        entries = entries.prepend(change)
        prefs.edit().putString(key, entries.joinToString("\n") { it.encode() }).apply()
    }
    fun clear() {
        entries = emptyList()
        prefs.edit().remove(key).apply()
    }
}

// All inputs run on the foreground main dispatcher. Use source timestamps,
// never the time of a recomposition. A new session cannot inherit a baseline.
internal class RouteSession(private val id: Identity, initial: WifiPhase?, private val since: Long,
                            private val save: (Transition) -> Unit) {
    private val tracker = RouteTracker()
    private var phase = initial
    private var lastOrder = 0L

    fun network(next: WifiPhase, now: Long) {
        if (phase == next) return
        phase = next
        tracker.observe(next, 0, false, now, 0)
    }

    fun sample(identity: Identity, order: Long, elapsed: Long, at: Long, voice: Int, lost: Boolean) {
        if (identity != id || elapsed < since || order <= lastOrder) return
        if (phase == WifiPhase.OFFLINE && voice and 2 != 0) return
        lastOrder = order
        tracker.observe(phase, voice, lost, elapsed, at)?.let(save)
    }
}

internal fun List<Transition>.averages(): Map<Pair<Route, Route>, Long> =
    groupBy { it.from to it.to }.mapNotNull { (direction, changes) ->
        val times = changes.mapNotNull { it.duration }
        if (times.isEmpty()) null else direction to (times.sum() + times.size / 2) / times.size
    }.toMap()

@Composable
internal fun DetailPage(title: String, back: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = back)
    val t = MaterialTheme.typography
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, modifier = Modifier.testTag("detailBack")) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, localized(R.string.demo_back, "Назад"))
            }
            Text(title, style = t.headlineSmall, modifier = Modifier.weight(1f).semantics { heading() })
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
internal fun HistoryPage(journal: VoiceJournal, sim: String, back: () -> Unit) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val entries = journal.entries
    val averages = remember(entries) { entries.averages() }
    val max = entries.mapNotNull { it.duration }.maxOrNull() ?: 1L
    val locale = context.resources.configuration.locales[0]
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
        if (averages.isNotEmpty()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp),
                color = c.primaryContainer, contentColor = c.onPrimaryContainer) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(localized(R.string.history_average, "Среднее время"), style = t.labelLarge)
                    averages.forEach { (pair, ms) ->
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) {},
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(direction(pair.first, pair.second), Modifier.weight(1f), style = t.titleMedium)
                            Text(duration(ms), style = t.titleLarge)
                        }
                    }
                }
            }
        }
        Text(localized(R.string.history_hint, "Время от первого сигнала смены сети до подтверждения голоса. Только при открытом приложении."),
            style = t.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp))
        if (entries.isEmpty()) {
            Text(localized(R.string.history_empty, "Переходов пока нет"), style = t.bodyLarge,
                modifier = Modifier.padding(12.dp))
        } else {
            SettingsGroup(localized(R.string.history_recent, "Последние переходы")) {
                entries.forEachIndexed { index, change ->
                    if (index != 0) HorizontalDivider(color = c.outlineVariant)
                    Column(Modifier.padding(vertical = 12.dp).semantics(mergeDescendants = true) {}) {
                        val at = Date(change.at)
                        val tone = if (change.to == Route.VoWiFi) c.primary else c.tertiary
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(direction(change.from, change.to), style = t.titleSmall)
                                Text(date.format(at) + " · " + clock.format(at), style = t.bodySmall,
                                    color = c.onSurfaceVariant)
                            }
                            Text(duration(change.duration), style = t.titleMedium, color = tone)
                        }
                        change.duration?.let { ms ->
                            val shape = RoundedCornerShape(4.dp)
                            Box(Modifier.padding(top = 9.dp).fillMaxWidth().height(6.dp)
                                .background(tone.copy(alpha = .12f), shape)) {
                                Box(Modifier.fillMaxHeight().fillMaxWidth(ms.toFloat() / max).background(tone, shape))
                            }
                        }
                    }
                }
            }
            TextButton(onClick = journal::clear, modifier = Modifier.testTag("clearHistory")) {
                Text(localized(R.string.history_clear, "Очистить историю"))
            }
        }
    }
}
