package win.tshm.signalims.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.localized
import win.tshm.signalims.control.Identity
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

@Composable
internal fun rememberJournal(id: Identity?, visible: Boolean, phase: WifiPhase?,
                             voice: Int, registering: Boolean): VoiceJournal? {
    val context = LocalContext.current
    val journal = remember(context, id) { id?.let { VoiceJournal(context, it) } }
    val tracker = remember(id, visible) { RouteTracker() }
    LaunchedEffect(tracker, phase, voice, registering) {
        if (visible && journal != null) {
            tracker.observe(phase, voice, registering, SystemClock.elapsedRealtime(),
                System.currentTimeMillis())?.let(journal::append)
        }
    }
    return journal
}

@Composable
internal fun HistorySection(journal: VoiceJournal) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val entries = journal.entries
    val title = localized(R.string.history_title, "История переключений")
    HorizontalDivider()
    Text(title, style = type.titleSmall, color = colors.primary, modifier = Modifier.padding(top = 8.dp))
    Text(localized(R.string.history_hint, "Время от первого сигнала смены сети до подтверждения голоса. Только при открытом приложении."),
        style = type.bodySmall, color = colors.onSurfaceVariant)
    if (entries.isEmpty()) {
        Text(localized(R.string.history_empty, "Переходов пока нет"), style = type.bodyMedium,
            modifier = Modifier.padding(vertical = 8.dp))
        return
    }
    val locale = context.resources.configuration.locales[0]
    val clock = android.text.format.DateFormat.getTimeFormat(context)
    val day = android.text.format.DateFormat.getDateFormat(context)
    entries.forEach { change ->
        val date = Date(change.at)
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("\u2066${change.from} → ${change.to}\u2069", style = type.titleSmall)
                Text(day.format(date) + " · " + clock.format(date), style = type.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            Text(change.duration?.let {
                val value = String.format(locale, "%.1f", it / 1000.0)
                localized(R.string.history_duration, "$value с", value)
            } ?: "—", style = type.titleMedium, color = colors.primary)
        }
    }
    TextButton(onClick = journal::clear, modifier = Modifier.testTag("clearHistory")) {
        Text(localized(R.string.history_clear, "Очистить историю"))
    }
}
