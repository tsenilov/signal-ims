package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.control.HeaderFrame
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import win.tshm.signalims.localized
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.distinctUntilChanged
import win.tshm.signalims.control.ControlState
import win.tshm.signalims.control.NO_WIFI
import win.tshm.signalims.control.Identity
import win.tshm.signalims.control.NetworkFindings
import win.tshm.signalims.control.monotonicMs
import win.tshm.signalims.control.previewFor
import kotlinx.coroutines.flow.collect
import win.tshm.signalims.control.ImsEvents
import win.tshm.signalims.control.LiveIms
import win.tshm.signalims.control.keepsNegative
import win.tshm.signalims.control.voiceReading
import win.tshm.signalims.control.readCurrentEvent
import win.tshm.signalims.control.accepted
import win.tshm.signalims.control.OfflineReading
import win.tshm.signalims.control.LineState
import win.tshm.signalims.control.offlineReading
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import win.tshm.signalims.control.ImsController

internal data class SimSummary(
    val subId: Int,
    val slot: Int,
    val carrier: String,
    val embedded: Boolean,
    val profile: Map<ProfileFlag, Policy>,
    val options: Map<win.tshm.signalims.control.Option, String> = emptyMap(),
    val operator: Operator? = null,
    val identity: Identity? = null,
    val nr: NrPolicy = NrPolicy.Unknown,
    val matchingDisplay: Set<win.tshm.signalims.control.Option> = emptySet(),
) {
    val yandexSim get() = operator?.international == "Yandex"
    val name get() = operator?.let {
        if (win.tshm.signalims.appLanguage() == "ru") it.russian else it.international
    } ?: carrier.ifBlank { localized(R.string.sim_unknown_carrier, "Оператор неизвестен") }
    val location: String get() {
        val position = if (slot >= 0) localized(R.string.sim_slot_1, "Слот ${slot + 1}", slot + 1) else localized(R.string.sim_unknown_slot, "Слот неизвестен")
        val kind = if (embedded) "eSIM" else localized(R.string.sim_physical_sim, "Физическая SIM")
        return "$position · $kind"
    }
}

internal enum class WifiPhase { OFFLINE, CHECKING, ONLINE }

// This identity is the effect key. Discovery ending without a connection
// must attach the selected listener even if the SIM list never changed.
internal fun ControlState.localListener(id: Identity?) = id?.takeUnless { connected || busy }

// Keep a history page opened during discovery in the same composition,
// including its scroll position and any pending undo, until explicit dismissal.
internal fun ControlState.showLocalDetail(history: Boolean, diagnosis: Boolean, line: LineState?) =
    history || (diagnosis && (!connected || line == null))

// The connection can publish its first line while the history read still
// holds the radio lock. Await idle within the selected event's lifetime.
internal suspend fun Flow<ControlState>.awaitVoiceConfirmation(event: LiveIms): Boolean {
    val state = kotlinx.coroutines.withTimeoutOrNull(12_000L) {
        first { !it.connected || (!it.busy && !it.searching && it.watching == null) }
    } ?: return false
    val row = state.lines[event.identity.subId] ?: return false
    return state.connected && row.slot == event.identity.slot && row.voiceOrder < event.order
}

private sealed interface Sims {
    data object Loading : Sims
    data object Denied : Sims
    data object Unavailable : Sims
    data class Active(val items: List<SimSummary>) : Sims
}

// Subscription IDs only link a displayed slot to a live reading. Never save them in a Bundle.
private fun readActiveSims(context: Context): Sims {
    if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
        return Sims.Denied
    }
    return try {
        val manager = context.getSystemService(SubscriptionManager::class.java)
        val active = manager?.activeSubscriptionInfoList ?: return Sims.Unavailable
        Sims.Active(active.map { info ->
            readSummary(context, info.subscriptionId, info.simSlotIndex,
                info.carrierName?.toString()?.trim().orEmpty(), info.isEmbedded, info.mccString, info.countryIso)
                .copy(identity = Identity(info.subscriptionId, info.simSlotIndex, info.carrierId, info.isEmbedded))
        }.sortedBy { it.slot })
    } catch (_: SecurityException) {
        // Permission can be revoked between the permission check and the binder call.
        Sims.Denied
    } catch (_: UnsupportedOperationException) {
        Sims.Unavailable
    } catch (_: IllegalStateException) {
        Sims.Unavailable
    }
}

// Observe the foreground default network only. No SSID, address or background service.
private fun ConnectivityManager.wifiChanges() = callbackFlow<Network?> {
    var current: Network? = null
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            current = network
            trySend(network.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) })
        }
        override fun onLost(network: Network) {
            if (network == current) {
                current = null
                trySend(null)
            }
        }
    }
    val initial = activeNetwork
    trySend(initial?.takeIf { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true })
    try {
        registerDefaultNetworkCallback(callback)
    } catch (_: RuntimeException) {
        close()
        return@callbackFlow
    }
    awaitClose { runCatching { unregisterNetworkCallback(callback) } }
}.distinctUntilChanged()

// Keep only labels for missing subscriptions, in memory for this screen.
// Never use a slot, name or inactive tab to find an editor or journal.
internal data class SimTab(val token: String, val slot: Int, val name: String)
internal data class SimTabs(val active: List<SimTab>, val missing: List<SimTab>, val selected: String?) {
    fun update(current: List<SimTab>): SimTabs {
        val absent = (missing + active).filter { old ->
            current.none { it.token == old.token || (it.slot == old.slot && old.token != selected) }
        }.distinctBy { it.slot }
        val keep = selected?.takeIf { key -> (current + absent).any { it.token == key } }
        return SimTabs(current, absent, keep ?: current.firstOrNull()?.token ?: selected)
    }
}

@Composable
private fun LineTabs(tabs: SimTabs, enabled: Boolean, select: (String) -> Unit) {
    if (tabs.active.size + tabs.missing.size > 1 && tabs.active.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.active.forEach { item ->
                FilterChip(selected = item.token == tabs.selected, onClick = { select(item.token) },
                    enabled = enabled, modifier = Modifier.weight(1f),
                    label = { Text("${item.slot + 1} · ${item.name}") })
            }
        }
    }
    tabs.missing.forEach { item ->
        Text(androidx.compose.ui.res.stringResource(R.string.sim_temporarily_unavailable,
            "${item.slot + 1} · ${item.name}"), Modifier.padding(vertical = 6.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal data class LineHistory(val journal: VoiceJournal, val session: RouteSession?)

// Keep the journal (including undo) with the full SIM identity. The timer
// also belongs to one uninterrupted foreground interval. Network changes
// are measured by the existing session and must not create another one.
@Composable
internal fun rememberLineHistories(context: Context, ids: List<Identity>, wifi: WifiPhase?,
                                   recording: Boolean, since: Long): Map<Identity, LineHistory> {
    val histories = mutableMapOf<Identity, LineHistory>()
    for (id in ids) key(id) {
        val journal = remember(context) { VoiceJournal(context, id) }
        val session = if (recording) remember(journal, since) {
            RouteSession(id, wifi, since, journal::append)
        } else null
        histories[id] = LineHistory(journal, session)
    }
    return histories
}

@Composable
internal fun MySims(
    controller: ImsController,
    requested: Boolean,
    onRequestFinished: () -> Unit,
    onPermissionSettings: () -> Unit,
    onNetwork: (Int?) -> Unit,
) {
    val context = LocalContext.current
    val control by controller.state.collectAsStateWithLifecycle()
    var wifi by remember { mutableStateOf<WifiPhase?>(null) }
    var previousWifi by remember { mutableStateOf<Network?>(null) }
    var pausedAt by remember { mutableStateOf<Long?>(null) }
    val accessRequested by rememberUpdatedState(requested)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var visible by remember(lifecycle) { mutableStateOf(false) }
    var resumed by remember(lifecycle) { mutableStateOf(false) }
    var foregroundSince by remember(lifecycle) { mutableStateOf(monotonicMs()) }
    var sessions by remember { mutableStateOf(emptyMap<Identity, RouteSession>()) }
    var revision by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onRequestFinished()
        revision++
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    visible = true
                    ImsEvents.start()
                }
                Lifecycle.Event.ON_STOP -> {
                    visible = false
                    controller.stopObserving(briefReturn = wifi == WifiPhase.ONLINE &&
                        (context as? android.app.Activity)?.isFinishing == false, network = previousWifi)
                }
                Lifecycle.Event.ON_RESUME -> {
                    val since = pausedAt
                    val network = previousWifi
                    pausedAt = null
                    if (accessRequested && network != null && since != null && wifi == WifiPhase.ONLINE)
                        controller.resumeOnWifi(network, android.os.SystemClock.elapsedRealtime() - since)
                    foregroundSince = monotonicMs()
                    resumed = true
                    // Pause and resume may occur between two Compose frames.
                    revision++
                }
                Lifecycle.Event.ON_PAUSE -> {
                    pausedAt = android.os.SystemClock.elapsedRealtime()
                    controller.pauseResumeCheck()
                    sessions = emptyMap()
                    resumed = false
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (visible) controller.stopObserving()
        }
    }
    var powerOff by remember { mutableStateOf(false) }
    // A default-network callback can arrive seconds after Wi-Fi starts turning off.
    // The broadcast can only lock editing. Unlocking still requires a real network.
    DisposableEffect(context, controller, visible, requested) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
                val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                if (!isInitialStickyBroadcast) {
                    when (state) {
                        WifiManager.WIFI_STATE_ENABLING -> sessions.values.forEach { it.connecting(monotonicMs()) }
                        WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING -> sessions.values.forEach { it.cancelConnection() }
                    }
                }
                powerOff = wifiBlocked(state, powerOff)
                controller.wifiPowerOff = powerOff
                if (powerOff) {
                    sessions.values.forEach { it.network(WifiPhase.OFFLINE, monotonicMs()) }
                    wifi = WifiPhase.OFFLINE
                    previousWifi = null
                }
            }
        }
        val registered = visible && requested && runCatching {
            val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
            if (android.os.Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
        }.isSuccess
        onDispose {
            if (registered) context.unregisterReceiver(receiver)
            controller.wifiPowerOff = false
            powerOff = false
        }
    }
    // Android may finish loading the second SIM after the foreground read.
    // Invalidate only the local subscription list, never the controller.
    var subscriptionRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(context, requested, resumed) {
        val manager = context.getSystemService(SubscriptionManager::class.java)
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() { subscriptionRevision++ }
        }
        val registered = requested && resumed && manager != null &&
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            runCatching { manager.addOnSubscriptionsChangedListener(context.mainExecutor, listener) }.isSuccess
        onDispose {
            if (registered) runCatching { manager?.removeOnSubscriptionsChangedListener(listener) }
        }
    }
    val state by produceState<Sims>(Sims.Loading, requested, resumed, revision, subscriptionRevision, control.lines.keys, control.busy) {
        // Discovery can take several seconds. Resolve the current subscriptions
        // locally so the journal is available before a connection is established.
        // While editing, continue to wait for the full readback.
        if (requested && resumed && (!control.busy || !control.connected)) {
            value = withContext(Dispatchers.IO) { readActiveSims(context) }
        }
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val request = { permission.launch(Manifest.permission.READ_PHONE_STATE) }
    val items = (state as? Sims.Active)?.items.orEmpty()
    val canConnect = requested && items.isNotEmpty()
    val tabs = remember(context) { context.getSharedPreferences("sim_tabs", Context.MODE_PRIVATE) }
    var previousTabs by remember(tabs, requested) {
        mutableStateOf(SimTabs(emptyList(), emptyList(), tabs.getString("last", null)))
    }
    val tabKeys = remember(items) { items.associateWith { it.identity?.fileName } }
    val choices = remember(tabKeys, previousTabs, state) {
        if (state == Sims.Denied) SimTabs(emptyList(), emptyList(), null)
        else previousTabs.update(items.mapNotNull { item ->
            tabKeys[item]?.let { SimTab(it, item.slot, item.name) }
        })
    }
    SideEffect { previousTabs = choices }
    fun selectTab(token: String) {
        if (choices.active.none { it.token == token }) return
        previousTabs = choices.copy(selected = token)
        tabs.edit().putString("last", token).apply()
    }
    val sim = items.firstOrNull { choices.selected != null && tabKeys[it] == choices.selected }
    val identity = sim?.identity
    val line = sim?.let { item -> control.lines[item.subId]?.takeIf {
        it.slot == item.slot && item.identity?.let(controller::matches) == true
    } }
    val observedLine by rememberUpdatedState(line)
    val activeIds = items.mapNotNull { it.identity }
    val recording = resumed && visible && requested
    val histories = rememberLineHistories(context, activeIds, wifi, recording, foregroundSince)
    val journals = histories.mapValues { it.value.journal }
    val journal = journals[identity]
    // Both layouts own the same timer. Publishing another line or history
    // must not restart a dwell when the selected title remains on screen.
    val header = remember(controller) { mutableStateOf<HeaderFrame?>(null) }
    LaunchedEffect(controller, recording, lifecycle) {
        if (!recording) return@LaunchedEffect
        combine(controller.frameSession, snapshotFlow { header.value?.title }) { session, title ->
            session to title
        }.collectLatest { (session, title) ->
            if (session == null || title == null || session.id != title.id) return@collectLatest
            // A newer reading with the same title must not cancel an active dwell.
            // If that dwell failed validation, try again on the next reading.
            snapshotFlow { header.value }.collect { observed ->
                if (observed?.title != title) return@collect
                withFrameNanos { }
                val frame = header.value?.takeIf { it.title == title } ?: return@collect
                if (controller.frameSession.value === session &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    controller.voiceDisplayed(frame) { header.value }
            }
        }
    }
    // A full read already covers both SIMs. Import each result only under its
    // verified identity, without selecting another tab or opening a connection.
    LaunchedEffect(journals, recording, control.lines) {
        if (recording) for ((id, history) in journals) {
            val row = control.lines[id.subId] ?: continue
            if (row.slot != id.slot || !controller.matches(id)) continue
            history.recordNetwork(row.findings)
            val at = row.checkedAt
            if (!row.previousOnly && at != null) history.rememberStatus(at, row.voiceSnapshot(), row.voiceOrder)
        }
    }
    // A first reading can arrive while the subscription list is still loading.
    // Accept it only from this foreground interval, never from a previous visit.
    SideEffect {
        sessions = if (resumed && recording) histories.mapValues { checkNotNull(it.value.session) }
            else emptyMap()
    }
    LaunchedEffect(sessions, controller) {
        val active = sessions
        if (active.isEmpty()) return@LaunchedEffect
        controller.state.collect { state ->
            if (sessions !== active) return@collect
            for ((id, tracker) in active) {
                if (!state.connected && !ImsEvents.attached(id)) tracker.gap()
                if (!controller.matches(id)) continue
                val update = state.lines[id.subId] ?: continue
                val signal = ImsEvents.historyEvents.value[id]
                if (!state.connected || update.previousOnly || update.slot != id.slot ||
                    (signal != null && signal.order > update.voiceOrder)) continue
                tracker.sample(id, update.voiceOrder, update.voiceElapsed, update.checkedAt ?: continue,
                    update.voiceSnapshot().confirmedVoice, update.registered == false)
            }
        }
    }
    // Selected-line readings are validated by the UI below. For other lines,
    // use only complete callbacks. Never open ADB or poll an idle subscription.
    for ((id, tracker) in sessions) key(id) {
        LaunchedEffect(tracker, identity == id) {
            ImsEvents.historyEvents.map { it[id] }.distinctUntilChanged().collectLatest { signal ->
                if (sessions[id] !== tracker || signal == null || signal.elapsed < foregroundSince ||
                    !ImsEvents.attached(id)) return@collectLatest
                if (signal.registered == null) return@collectLatest
                if (!signal.registered) {
                    tracker.sample(id, signal.order, signal.elapsed, signal.observedAt, 0, true)
                } else if (identity != id && signal.voice == true) {
                    val history = journals[id] ?: return@collectLatest
                    fun current() = sessions[id] === tracker && ImsEvents.historyEvents.value[id] == signal &&
                        ImsEvents.attached(id) && tracker.accepts(id, signal.order, signal.elapsed) &&
                        signal.order > (controller.state.value.lines[id.subId]?.voiceOrder ?: 0L)
                    if (!current()) return@collectLatest
                    suspend fun readRoute() = withContext(Dispatchers.IO) {
                        try { context.voiceReading(id, signal) } catch (_: RuntimeException) { null }
                    }
                    var sample = readRoute() ?: return@collectLatest
                    if (signal.bearer == win.tshm.signalims.control.Bearer.CELL &&
                        sample.snapshot.confirmedVoice == 0) {
                        delay(850)
                        if (!current()) return@collectLatest
                        sample = readRoute() ?: return@collectLatest
                    }
                    if (current()) tracker.otherLine(signal, sample, history)
                }
            }
        }
    }
    fun recordSignal(signal: LiveIms, result: OfflineReading) {
        if (result.id == signal.identity && result.order == signal.order && signal == ImsEvents.latest.value)
            journals[result.id]?.rememberStatus(result.at, result.snapshot, result.order)
        if (signal == ImsEvents.latest.value && result.order == signal.order &&
            result.snapshot.confirmedVoice != 0 && signal.order > (observedLine?.voiceOrder ?: 0L))
            sessions[result.id]?.sample(result.id, signal.order, signal.elapsed, signal.observedAt,
                result.snapshot.confirmedVoice, false)
    }
    // Keep only timestamps across network changes. Never cache a bearer or
    // capability here. Drop removed subscriptions and clear on screen disposal.
    val times = remember { CheckTimes() }
    LaunchedEffect(items) { times.retain(items.mapNotNull { it.identity }) }
    val latest by ImsEvents.latest.collectAsStateWithLifecycle()
    val event = latest?.takeIf { it.identity == identity }
    var reading by remember(identity, wifi, revision, event, resumed) { mutableStateOf<OfflineReading?>(null) }
    val observed = identity?.takeIf { visible && requested }
    LaunchedEffect(controller, observed, control.connected) {
        if (observed != null && control.connected) ImsEvents.start()
        ImsEvents.select(observed)
    }
    val localListener = control.localListener(observed)
    LaunchedEffect(context, localListener) {
        if (localListener != null && !ImsEvents.attached(localListener))
            withContext(Dispatchers.IO) { runCatching { ImsEvents.attach(context, localListener) } }
    }

    val transitioning = event != null && event.registered == null &&
        event.order > (line?.voiceOrder ?: identity?.let { control.previewFor(it)?.voiceOrder } ?: 0L)
    val registering = transitioning && event?.registering == true
    var resolving by remember(identity, wifi, event, recording, revision, control.connected) {
        mutableStateOf(recording && wifi == WifiPhase.ONLINE && transitioning && control.connected)
    }
    // Transport changes can arrive well after Wi-Fi is back, or without
    // a default network change at all. Cancel on pause or on a newer event.
    LaunchedEffect(recording, identity, wifi, event, revision, control.connected) {
        if (!recording || event == null || identity == null ||
            (wifi != WifiPhase.ONLINE && wifi != WifiPhase.CHECKING)) return@LaunchedEffect
        if (wifi == WifiPhase.CHECKING && !event.accepted(identity, observedLine)) return@LaunchedEffect
        if (wifi == WifiPhase.ONLINE && event.order <= (observedLine?.voiceOrder ?: 0L)) return@LaunchedEffect
        // A capability callback can precede registration. Its snapshot cannot
        // answer this question, even if Android grants the subscription read.
        if (wifi == WifiPhase.ONLINE && event.registered == null) {
            if (!control.connected) return@LaunchedEffect
            try {
                delay(200)
                if (controller.state.awaitVoiceConfirmation(event)) controller.confirmEvent(event)
            } finally { resolving = false }
            return@LaunchedEffect
        }
        val fresh = reading?.takeIf { control.connected && it.matchesCallback(event) &&
            ImsEvents.latest.value == event } ?: readCurrentEvent(event, { ImsEvents.latest.value }, { delay(it) }) {
            withContext(Dispatchers.IO) {
                try { context.voiceReading(identity, event) } catch (_: RuntimeException) { null }
            }
        }
        if (fresh == null) {
            if (control.connected && wifi == WifiPhase.ONLINE && event.registered == true &&
                controller.state.awaitVoiceConfirmation(event)) controller.confirmEvent(event)
            return@LaunchedEffect
        }
        if (!ImsEvents.attached(identity)) return@LaunchedEffect
        reading = fresh
        recordSignal(event, fresh)
        if (!control.connected || wifi != WifiPhase.ONLINE) return@LaunchedEffect
        controller.acceptReading(fresh)
        if (event.registered == true && (event.voice == null ||
                (event.voice && fresh.snapshot.confirmedVoice == 0))) {
            resolving = true
            try {
                // Let a companion capability callback cancel the fallback first.
                delay(200)
                if (controller.state.awaitVoiceConfirmation(event)) controller.confirmEvent(event)
            } finally { resolving = false }
        }
    }

    // Only consult the selected subscription. A change to its event invalidates a
    // pending read. Bounded rechecks let Android settle its voice network type.
    LaunchedEffect(resumed, identity, wifi, event, revision) {
        if (!resumed || identity == null || wifi != WifiPhase.OFFLINE) return@LaunchedEffect
        reading = null
        for (pause in listOf(0L, 1300L, 2300L, 3500L, 6000L, 12000L)) {
            delay(pause)
            val fresh = withContext(Dispatchers.IO) {
                try { context.offlineReading(identity, event, observedLine) }
                catch (_: RuntimeException) { null }
            }
            reading = fresh
            if (event.settledWithoutVoice(fresh)) {
                if (event != null && fresh != null) recordSignal(event, fresh)
                break
            }
            if (fresh != null && fresh.snapshot.confirmedVoice != 0) {
                if (event != null) recordSignal(event, fresh)
                break
            }
        }
    }

    val currentSim by rememberUpdatedState(sim)
    LaunchedEffect(resumed, requested, controller, powerOff, foregroundSince) {
        if (!resumed || !requested || powerOff) return@LaunchedEffect
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@LaunchedEffect
        cm.wifiChanges().onEach { network ->
            // Lock the screen before waiting for a previous shell read to finish.
            if (network == null) {
                controller.pauseResumeCheck()
                sessions.values.forEach { it.network(WifiPhase.OFFLINE, monotonicMs()) }
                previousWifi = null
                wifi = WifiPhase.OFFLINE
            } else if (!controller.wifiPowerOff && (wifi == WifiPhase.OFFLINE ||
                    previousWifi != null && previousWifi != network)) {
                sessions.values.forEach { it.network(WifiPhase.CHECKING, monotonicMs()) }
            }
        }.collectLatest { network ->
            if (network == null || controller.wifiPowerOff) return@collectLatest
            val initial = previousWifi == null && wifi == null
            val returned = wifi == WifiPhase.OFFLINE || wifi == WifiPhase.CHECKING ||
                (previousWifi != null && previousWifi != network)
            previousWifi = network
            if (returned) {
                controller.pauseResumeCheck()
                wifi = WifiPhase.CHECKING
                delay(1200)
                controller.wifiReturned()
            } else if (initial && controller.state.value.connected) controller.screenRecreated(network)
            else if (resumed) controller.resumeStartup(network)
            if (controller.wifiPowerOff) return@collectLatest
            sessions.values.forEach { it.network(WifiPhase.ONLINE, monotonicMs()) }
            wifi = WifiPhase.ONLINE
            if (returned) currentSim?.let { controller.followWifi(it.subId, true) }
        }
    }
    val reload = { revision++; if (wifi != WifiPhase.OFFLINE) controller.refresh() }
    val local = reading?.takeIf { it.id == identity && wifi == WifiPhase.OFFLINE }

    // Give the modem a chance to register on LTE before suggesting Wi-Fi.
    // The timer is per transition and cannot be extended by repeated callbacks.
    var settling by remember(wifi, identity) { mutableStateOf(wifi == WifiPhase.OFFLINE && control.connected) }
    LaunchedEffect(wifi, identity) {
        if (settling) {
            delay(6000)
            settling = false
        }
    }
    val reconnecting = wifi == WifiPhase.CHECKING
    val cell = reading?.takeIf {
        reconnecting && identity != null && event != null && event.accepted(identity, line) &&
            it.id == identity && it.order == event.order && (it.snapshot.confirmedVoice == 1 || it.snapshot.confirmedVoice == 4)
    }
    val checking = wifi == null || (reconnecting && cell == null) ||
        (settling && local?.snapshot?.registered == null && control.connected)
    var localHistory by remember(identity) { mutableStateOf(false) }
    val diagnosis = remember(requested) { DiagnosisNavigation() }
    if (requested && choices.missing.any { it.token == choices.selected }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            LineTabs(choices, !control.busy, ::selectTab)
            @Composable fun retry() {
                TextButton(onClick = { subscriptionRevision++ }, enabled = !control.busy) {
                    Text(localized(R.string.refresh, "Обновить"))
                }
            }
            if (diagnosis.visible) DetailPage(localized(R.string.self_check, "Самодиагностика"), diagnosis::close) { retry() }
            else retry()
        }
        return
    }
    if (requested && sim != null && journal != null && identity != null &&
        control.showLocalDetail(localHistory, diagnosis.visible, line)) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 16.dp)) { LineTabs(choices, !control.busy, ::selectTab) }
            key(identity) {
                if (localHistory) {
                    HistoryPage(journal, sim.name, diagnose = { localHistory = false; diagnosis.open(identity) }) { localHistory = false }
                } else {
                    val status = LineState(sim.slot, null, null, null)
                    val live = if (wifi == WifiPhase.ONLINE) status.withEvent(identity, event, reading)
                        else status.offline(local ?: cell)
                    DiagnosisPage(sim.name, identity, controller, wifi == WifiPhase.ONLINE, live, nr = sim.nr,
                        isYandex = sim.yandexSim, sim = sim, journal = journal, navigation = diagnosis, back = diagnosis::close)
                }
            }
        }
        return
    }
    if (requested && control.connected && sim != null && line != null) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 16.dp)) { LineTabs(choices, !control.busy, ::selectTab) }
            key(identity) {
                val display = if (reconnecting) line.offline(cell)
                    else if (wifi == WifiPhase.OFFLINE) line.offline(local)
                    else line.withEvent(identity, event, reading)
                // A later timestamp from another route can label a gap, but
                // must never make an earlier voice reading appear current.
                val lastCheck = if (display.registered == null) times.latest(identity, display.checkedAt)
                    else display.checkedAt
                SideEffect { times.record(identity, lastCheck) }
                val now = lastCheck?.let { checkClock(it, it) }
                val timed = display.copy(checkedAt = lastCheck).forDisplay(now)
                CarrierEditor(sim, timed, control, controller, reload, { onNetwork(sim.subId) }, displayTime = now,
                    hasSecondSim = items.size > 1, checking = checking, journal = journal, reconnecting = reconnecting, diagnosis = diagnosis, header = header,
                    resolving = resolving && display.voiceSnapshot().confirmedVoice == 0, registering = registering)
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (requested && sim != null && journal != null) {
            LineTabs(choices, !control.busy, ::selectTab)
            val offline = wifi == WifiPhase.OFFLINE
            val blank = LineState(sim.slot, null, null, null)
            val preview = if (recording && wifi == WifiPhase.ONLINE) control.previewFor(journal.id) else null
            val actual = if (offline) blank.offline(local)
                else if (wifi == WifiPhase.ONLINE) (preview ?: blank).withEvent(identity, event, reading) else blank
            val saved = journal.lastStatus
            val at = actual.checkedAt ?: saved?.at
            val now = at?.let { checkClock(it, it) }
            val display = actual.startupDisplay(saved, offline, now)
            VoiceHeader(sim, display,
                busy = control.busy, watching = false, checking = false, refresh = reload, displayTime = now,
                showRefresh = offline, accessMissing = !offline, resolving = transitioning && control.busy && wifi == WifiPhase.ONLINE,
                openHistory = { localHistory = true },
                header = header, registering = registering)
        }
        if (canConnect || control.connected || control.searching || control.busy || control.message != null ||
            control.autoCount > 0) {
            WirelessAccess(control, controller, canConnect, wifi == WifiPhase.OFFLINE)
        }
        if (control.busy) return@Column
        if (requested && sim != null && journal != null && !control.searching) {
            DiagnoseButton(true) { diagnosis.open(identity) }
            CarrierDirectory(sim)
        }
        if (!requested) {
            SignalIllustration()
            Text(localized(R.string.sim_4g_and_wi_fi_calling, "Звонки по 4G и Wi-Fi"), style = type.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(localized(R.string.sim_allow_phone_access_then_connect_wireless, "Сначала разрешите доступ к телефону. Затем подключите беспроводную отладку и выберите функции SIM."))
            Button(onClick = request, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(localized(R.string.sim_allow_sim_access, "Разрешить доступ к SIM"))
            }
        } else when (state) {
            Sims.Loading -> Text(localized(R.string.sim_loading_sims, "Получаем список SIM…"))
            Sims.Denied -> {
                Text(localized(R.string.sim_allow_phone_access_to_read_sims, "Разрешите доступ к телефону для чтения SIM."))
                Button(onClick = request, modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.sim_ask_again, "Запросить снова")) }
                TextButton(onClick = onPermissionSettings) { Text(localized(R.string.sim_app_permissions, "Разрешения приложения")) }
            }
            Sims.Unavailable -> Text(localized(R.string.sim_android_did_not_return_a_sim, "Android не предоставил список SIM."))
            is Sims.Active -> {
                if (items.isEmpty()) Text(localized(R.string.sim_no_active_sims_found, "Активных SIM не найдено."))
                if (!control.searching && journal == null) for (item in items) {
                    Text(item.name + " · " + item.location, style = type.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
        if (requested && !control.searching && (items.isEmpty() || control.connected)) Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { onNetwork(sim?.subId) }) { Text(localized(R.string.sim_mobile_network, "Мобильная сеть")) }
            TextButton(onClick = reload, enabled = !control.busy) { Text(localized(R.string.refresh, "Обновить")) }
        }
    }
}

// Only the read-only header can show a saved route. A handover, a newer
// unresolved event or an expired record may retain a time but never the route.
internal fun LineState.startupDisplay(saved: PastVoice?, offline: Boolean, now: Long?): LineState {
    if (now == null || registered != null) return forDisplay(now)
    val previous = saved?.display(slot, now)
    if (!offline && voiceOrder == 0L && previous != null) return previous
    return copy(checkedAt = checkedAt ?: previous?.checkedAt)
}

// A fresh read can unlock the status display only. All mutation paths still see NO_WIFI.
internal fun LineState.offline(reading: OfflineReading?): LineState {
    val live = reading?.snapshot
    return copy(previousOnly = false, findings = NetworkFindings(), blocked = NO_WIFI, registered = live?.registered,
        wifiVoice = live?.wifiVoice, lteVoice = live?.lteVoice, nrVoice = live?.nrVoice,
        offlineLive = live?.registered != null,
        voiceOrder = reading?.order ?: 0L,
        checkedAt = if (live?.registered != null) reading.at else checkedAt)
}

// The preview and editor share a single foreground interval and listener.
internal fun OfflineReading.matchesCallback(event: LiveIms) =
    event.registered != null && id == event.identity && order == event.order && at == event.observedAt &&
        snapshot.registered == event.registered

// Overlay voice evidence only. Keep the saved profile and draft independent
// from registration, and hide the previous route while a new event is read.
internal fun LineState.withEvent(id: Identity?, event: LiveIms?, reading: OfflineReading?): LineState {
    if (id == null || event == null || event.identity != id || slot != id.slot ||
        event.order <= voiceOrder) return this
    val fresh = reading?.takeIf { it.matchesCallback(event) }?.snapshot
    if (fresh == null && keepsNegative(id, event)) return this
    return copy(previousOnly = false, serviceSample = null, findings = if (fresh?.registered == false && registered == false) findings
        else findings.historyOnly(),
        registered = fresh?.registered, lteVoice = fresh?.lteVoice,
        wifiVoice = fresh?.wifiVoice, nrVoice = fresh?.nrVoice,
        checkedAt = if (fresh?.registered == null) checkedAt else event.observedAt,
        voiceOrder = event.order, voiceElapsed = event.elapsed)
}

// View only. Expiry never clears the edit basis, triggers ADB or rewrites history.
internal fun LineState.forDisplay(now: Long?): LineState {
    if (now == null || checkedAt == null || registered == null) return this
    return when (readingAge(now - checkedAt, previousOnly)) {
        ReadingAge.CURRENT -> this
        ReadingAge.PREVIOUS -> if (previousOnly) this else copy(previousOnly = true)
        ReadingAge.EXPIRED -> copy(previousOnly = true, registered = null, lteVoice = null, wifiVoice = null,
            nrVoice = null, serviceSample = null)
    }
}

internal class CheckTimes {
    private val last = mutableMapOf<Identity, Long>()
    fun latest(id: Identity?, at: Long?): Long? {
        val saved = id?.let { last[it] } ?: return at
        return if (at == null || at < saved) saved else at
    }
    fun record(id: Identity?, at: Long?) {
        if (id != null && at != null) last[id] = maxOf(at, last[id] ?: at)
    }
    fun retain(active: List<Identity>) { last.keys.retainAll(active.toSet()) }
}

internal fun wifiBlocked(state: Int, wasBlocked: Boolean) = when (state) {
    WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING, WifiManager.WIFI_STATE_ENABLING -> true
    WifiManager.WIFI_STATE_ENABLED -> false
    else -> wasBlocked
}


// A network-type change alone cannot make a rejected registration voice-capable.
// A newer event restarts the effect immediately, even during the retry delay.
internal fun LiveIms?.settledWithoutVoice(sample: OfflineReading?): Boolean =
    this != null && sample != null && sample.id == identity && sample.order == order &&
        sample.at == observedAt && sample.snapshot.registered == registered && (registered == false || voice == false)
