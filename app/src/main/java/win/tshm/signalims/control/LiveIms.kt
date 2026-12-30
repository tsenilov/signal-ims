package win.tshm.signalims.control

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.AccessNetworkConstants
import android.telephony.TelephonyManager
import android.telephony.ims.ImsManager
import android.telephony.ims.ImsMmTelManager
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsRegistrationAttributes
import android.telephony.ims.RegistrationManager
import android.telephony.ims.feature.MmTelFeature
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

// No phone number, IMS URI or disconnect reason is retained. A radio type alone
// never establishes IMS registration or a voice capability.
internal enum class Bearer { CELL, WIFI, CROSS_SIM, OTHER }

internal data class ImsServices(val crossSim: Boolean? = null, val video: Boolean? = null, val sms: Boolean? = null)

// This optional detail belongs to one foreground read. Never persist it in
// the recovery journal or transfer it to a new route, line or observation.
class ServiceSample internal constructor(internal val id: Identity, val order: Long,
                                         val tech: Int, val video: Boolean?, val sms: Boolean?)

internal fun Snapshot.serviceTech(): Int? = when (confirmedVoice) {
    1 -> 0
    2 -> 1
    4 -> 3
    else -> null
}

internal fun serviceSample(output: String, id: Identity, order: Long, voice: Snapshot): ServiceSample? {
    val row = output.lineSequence().map { it.trim() }.filter { it.startsWith("CAP1 ") }.singleOrNull() ?: return null
    if (order <= 0L || !Regex("CAP1 [013][01?]{2}").matches(row)) return null
    val tech = voice.serviceTech()?.takeIf { it == row[5].digitToInt() } ?: return null
    fun bit(i: Int) = when (row[i]) { '1' -> true; '0' -> false; else -> null }
    return ServiceSample(id, order, tech, bit(6), bit(7))
}

// A verified callback can supply missing fields. A new or conflicting event
// invalidates the entire previous reading until its own route is confirmed.
internal fun Diagnosis.withServices(id: Identity, event: LiveIms?): Diagnosis {
    val route = voice?.confirmedVoice
    // A positive legacy IMS read has no bearer. It must not resurrect capabilities
    // from a rejected Wi-Fi event when that network has just disappeared.
    val current = event != null && event.identity == id && event.registered == true &&
        (issue != DiagnosticIssue.OFFLINE || (offlineEventOrder > 0L &&
            event.order == offlineEventOrder && event.bearer != Bearer.WIFI)) &&
        voice?.registered == true && event.order <= order && when (event.bearer) {
            Bearer.CELL -> route == 0 || route == 1 || route == 4
            Bearer.WIFI -> route == 0 || route == 2
            Bearer.CROSS_SIM -> route == 0
            else -> false
        }
    val sample = serviceSample?.takeIf {
        issue == null && it.id == id && it.order == order && it.tech == voice?.serviceTech() &&
            (event == null || current)
    }
    return copy(services = when {
        sample != null -> ImsServices(false, sample.video ?: event?.video, sample.sms ?: event?.sms)
        current -> ImsServices(event.bearer == Bearer.CROSS_SIM, event.video, event.sms)
        else -> ImsServices()
    })
}

// Clock changes and same-millisecond events must not reorder modem samples.
// Allocate the order BEFORE an asynchronous read, never on its return.
internal fun monotonicMs() = System.nanoTime() / 1_000_000L
private val voiceOrder = AtomicLong()
internal data class VoiceStamp(val order: Long = voiceOrder.incrementAndGet(),
                              val at: Long = System.currentTimeMillis(),
                              val elapsed: Long = monotonicMs())

internal data class LiveIms(
    val identity: Identity,
    val registered: Boolean?,
    val bearer: Bearer?,
    val voice: Boolean?,
    val observedAt: Long,
    val order: Long,
    val elapsed: Long = monotonicMs(),
    val video: Boolean? = null,
    val sms: Boolean? = null,
    val registering: Boolean = false,
) {
    fun snapshot(voiceNetwork: Int): Snapshot {
        val cell = bearer == Bearer.CELL
        val wifi = bearer == Bearer.WIFI
        val lte = voiceNetwork == TelephonyManager.NETWORK_TYPE_LTE
        val nr = voiceNetwork == TelephonyManager.NETWORK_TYPE_NR
        val ready = registered == true && voice == true
        return Snapshot(null, null, registered,
            if (voice == null || (cell && !lte && !nr)) null else ready && cell && lte,
            if (voice == null) null else ready && wifi,
            if (voice == null || (cell && !lte && !nr)) null else ready && cell && nr)
    }
}

internal class EventRequest(ids: Collection<Identity>, private val boundary: Long) {
    val key = UUID.randomUUID().toString()
    private val lines = ids.distinct()
    @Volatile private var open = true
    fun close() { open = false }
    fun current() = open && ImsEvents.visible && ImsEvents.stoppedAt == boundary

    // Each listener verifies its own subscription again. An unavailable or
    // replaced SIM must not cost the other line its callback.
    fun register(attach: (Identity) -> Boolean): Boolean {
        var observed = false
        for (line in lines) {
            if (!current()) break
            try {
                if (attach(line)) observed = true
            } catch (_: Exception) { /* Fall back to the snapshot for this line. */ }
        }
        return observed
    }
}

// A short, one-use request from our own foreground controller. No permissions,
// subscription IDs or profile commands are accepted from instrumentation arguments.
internal object EventRequests {
    private val pending = AtomicReference<EventRequest?>()
    fun <T> submit(ids: Collection<Identity>, invoke: (String) -> T): T {
        require(ids.isNotEmpty())
        val request = EventRequest(ids, ImsEvents.stoppedAt)
        check(pending.compareAndSet(null, request))
        return try { invoke(request.key) } finally {
            request.close()
            pending.compareAndSet(request, null)
        }
    }
    fun take(key: String): EventRequest? {
        val request = pending.get() ?: return null
        return request.takeIf { it.key == key && pending.compareAndSet(it, null) }
    }
}

internal fun eventCommand(key: String): String {
    require(UUID.fromString(key).toString() == key)
    // Listener setup is optional. Never hold up both snapshots for the
    // 13-second write watcher if another UI client owns automation.
    return "/system/bin/timeout 4 /system/bin/am instrument -w --no-restart -e observe $key win.tshm.signalims/.control.ProfileInstrumentation"
}

// A foreground session subscribes to active SIMs together. Changing the visible tab
// only selects an existing stream. No shell is opened by select() or stop().
internal const val BRIEF_RETURN_MS = 20_000L

internal fun retainForReturn(interactive: Boolean, connected: Boolean, busy: Boolean,
                             hasListeners: Boolean) = interactive && connected && !busy && hasListeners

internal fun withinBriefReturn(since: Long, now: Long) = now - since in 0L..BRIEF_RETURN_MS

internal fun uninterrupted(eventOrder: Long, stopped: Long, retained: Long, dirty: Boolean): Boolean =
    eventOrder > stopped || (retained > 0 && retained == stopped && !dirty)

internal fun keepListenerState(order: Long?, stop: Long, verified: Long): Boolean =
    order != null && (order > stop || (stop > 0L && verified == stop))

internal fun LiveIms.usableAfter(stop: Long, verified: Long) =
    keepListenerState(order, stop, verified)

internal fun LiveIms.sameRegistration(active: Boolean?, route: Bearer?) =
    registered != null && registered == active && bearer == route

internal fun LiveIms.sameCapabilities(call: Boolean, vt: Boolean, text: Boolean) =
    registered == true && voice == call && video == vt && sms == text

internal object ImsEvents {
    private val data = MutableStateFlow<LiveIms?>(null)
    val latest = data.asStateFlow()
    // Only existing foreground listeners feed history. Changing tabs does not
    // restart the other line or allocate a second telephony callback.
    private val byLine = MutableStateFlow<Map<Identity, LiveIms>>(emptyMap())
    val historyEvents = byLine.asStateFlow()
    private val listeners = mutableMapOf<Identity, Listener>()
    private val retired = mutableListOf<Listener>()
    @Volatile private var selected: Identity? = null
    @Volatile var visible = false
        private set
    @Volatile var stoppedAt = 0L
        private set
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var retainedAt = 0L
    @Volatile private var previousStop = 0L

    private var hiddenSince = 0L
    // Lifecycle and telephony callbacks run on the main executor. Avoid
    // contending with an unregister Binder call on the worker thread.
    fun start() {
        if (!visible && retainedAt != 0L &&
            !withinBriefReturn(hiddenSince, android.os.SystemClock.elapsedRealtime())) {
            retainedAt = 0L
        }
        visible = true
    }
    fun stop(brief: Boolean = false) {
        visible = false
        // Never allow a later brief stop to resurrect an event from an
        // earlier unverified interval (for example after screen lock).
        previousStop = stoppedAt
        stoppedAt = VoiceStamp().order
        retainedAt = if (brief) stoppedAt else 0L
        if (retainedAt != 0L) hiddenSince = android.os.SystemClock.elapsedRealtime()
        selected = null
        byLine.value = emptyMap()
        data.value = null
    }

    // The Activity's ViewModel can already be cleared when Compose disposes
    // the screen. Only this one-shot unregister belongs to the registry.
    // It opens no connection and does not retain the Activity or controller.
    fun releaseListeners() {
        val boundary = stoppedAt
        cleanup.launch {
            if (retainedAt == boundary) kotlinx.coroutines.delay(BRIEF_RETURN_MS)
            radioLock.withLock {
                synchronized(this@ImsEvents) {
                    if (!visible && stoppedAt == boundary) {
                        retainedAt = 0L
                        prune(emptySet())
                    }
                }
            }
        }
    }

    @Synchronized fun select(id: Identity?) {
        if (!visible) return
        selected = id
        val listener = id?.let { listeners[it] }
        data.value = listener?.last?.takeIf { it.usableAfter(stoppedAt, listener.verified) }
    }

    @Synchronized fun attached(id: Identity?): Boolean =
        if (id == null) listeners.isEmpty() else visible && listeners[id]?.enabled == true

    fun selected(id: Identity) = visible && selected == id
    fun accepts(id: Identity?) = id != null && visible

    // Observe all subscriptions without selecting another tab or polling a modem.
    // A short trip home can keep existing callbacks. Hidden events invalidate
    // reuse without retaining any new radio data or opening a connection.
    @Synchronized fun retainedEvents(ids: Set<Identity>): Map<Identity, LiveIms> {
        if (!visible) return emptyMap()
        return ids.mapNotNull { id ->
            val listener = listeners[id]?.takeIf { it.enabled } ?: return@mapNotNull null
            val event = listener.last ?: return@mapNotNull null
            // A hidden transition clears last on the affected listener only.
            val expired = !keepListenerState(event.order, previousStop, listener.verified)
            if (!uninterrupted(event.order, stoppedAt, retainedAt, expired)) return@mapNotNull null
            id to event
        }.toMap()
    }

    // Never republish an event superseded during the policy read. A concurrent
    // foreground callback stays in latest and takes precedence in the UI.
    @Synchronized fun confirmContinuity(events: Map<Identity, LiveIms>, boundary: Long): Set<Identity> {
        if (!visible || stoppedAt != boundary) return emptySet()
        val accepted = events.filter { (id, event) ->
            val listener = listeners[id]
            if (listener?.enabled != true || listener.last != event) false
            else { listener.verified = boundary; true }
        }
        selected?.let { accepted[it] }?.let { data.value = it }
        return accepted.keys
    }

    @Synchronized private fun publish(source: Listener) {
        if (!visible || listeners[source.id] !== source || !source.enabled) return
        val stamp = VoiceStamp()
        source.last = LiveIms(source.id, source.registered, source.bearer, source.voice, stamp.at, stamp.order,
            video = source.video, sms = source.sms, registering = source.registering)
        byLine.value = byLine.value + (source.id to requireNotNull(source.last))
        if (selected == source.id) data.value = source.last
    }

    // Some releases also require precise-phone permission to unregister. Keep
    // failed removals inert and retry inside the NEXT user session, never on a new socket.
    @Synchronized fun prune(active: Set<Identity>) {
        for (id in listeners.keys.toList()) if (id !in active) {
            val old = listeners.remove(id) ?: continue
            byLine.value = byLine.value - id
            if (selected == id) data.value = null
            old.last = null
            retired.add(old)
        }
        retired.removeAll { it.close() }
    }

    @SuppressLint("MissingPermission")
    @Synchronized fun attach(app: Context, id: Identity?): Boolean {
        if (id == null || !visible) return false
        if (attached(id)) return true
        retired.removeAll { it.close() }
        if (retired.any { it.id == id } || id !in app.activeLines()) return false
        val manager = app.getSystemService(ImsManager::class.java)?.getImsMmTelManager(id.subId)
            ?: return false
        val listener = Listener(id, manager)
        listeners[id] = listener
        try {
            manager.registerImsRegistrationCallback(app.mainExecutor, listener.registration)
            listener.enabled = true
            try {
                manager.registerMmTelCapabilityCallback(app.mainExecutor, listener.capability)
                listener.hasCapability = true
            } catch (_: Exception) { /* Registration is useful on its own. */ }
            return true
        } catch (e: Exception) {
            listeners.remove(id)
            throw e
        }
    }

    private class Listener(val id: Identity, val manager: ImsMmTelManager) {
        @Volatile var enabled = false
        @Volatile var verified = -1L
        @Volatile var last: LiveIms? = null
        var hasCapability = false
        var registered: Boolean? = null
        var registering = false
        var bearer: Bearer? = null
        var voice: Boolean? = null
        var video: Boolean? = null
        var sms: Boolean? = null

        private fun clearCapabilities() {
            voice = null
            video = null
            sms = null
        }

        private fun foregroundEvent(): Boolean {
            if (visible) return true
            last = null
            return false
        }

        // A fast stop/start can reuse a listener before deferred cleanup.
        // Never pair a new capability with the previous session's bearer.
        private fun clearPreviousSession() {
            if (keepListenerState(last?.order, stoppedAt, verified)) return
            registered = null
            registering = false
            bearer = null
            clearCapabilities()
        }

        private fun record(active: Boolean?, network: Bearer? = null) {
            // Some modems repeat the exact same registration while hidden.
            // Ignore duplicates only. A real transition still invalidates continuity.
            if (!visible && last?.sameRegistration(active, network) == true) return
            if (!foregroundEvent()) return
            clearPreviousSession()
            // The capability may arrive before the first registration, but a
            // confirmed capability on a previous transport cannot be reused.
            if (active != true || (bearer != null && network != bearer)) clearCapabilities()
            registered = active
            registering = active == null
            bearer = network
            publish(this)
        }
        val registration = object : RegistrationManager.RegistrationCallback() {
            override fun onRegistered(attributes: ImsRegistrationAttributes) {
                val route = when {
                    attributes.attributeFlags and ImsRegistrationAttributes.ATTR_EPDG_OVER_CELL_INTERNET != 0 -> Bearer.CROSS_SIM
                    attributes.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN -> Bearer.CELL
                    attributes.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WLAN -> Bearer.WIFI
                    else -> Bearer.OTHER
                }
                record(true, route)
            }
            override fun onRegistering(attributes: ImsRegistrationAttributes) = record(null)
            override fun onUnregistered(info: ImsReasonInfo) = record(false)
        }
        val capability = object : ImsMmTelManager.CapabilityCallback() {
            override fun onCapabilitiesStatusChanged(capabilities: MmTelFeature.MmTelCapabilities) {
                val call = capabilities.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VOICE)
                val vt = capabilities.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VIDEO)
                val text = capabilities.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_SMS)
                if (!visible && last?.sameCapabilities(call, vt, text) == true) return
                if (!foregroundEvent()) return
                clearPreviousSession()
                voice = call
                video = vt
                sms = text
                publish(this@Listener)
            }
        }

        @SuppressLint("MissingPermission")
        fun close(): Boolean {
            if (enabled) try {
                manager.unregisterImsRegistrationCallback(registration)
                enabled = false
            } catch (_: Exception) { /* Retry only in a foreground session. */ }
            if (hasCapability) try {
                manager.unregisterMmTelCapabilityCallback(capability)
                hasCapability = false
            } catch (_: Exception) { /* Same permission as registration on some devices. */ }
            return !enabled && !hasCapability
        }
    }
}

internal data class OfflineReading(val id: Identity, val snapshot: Snapshot, val at: Long, val order: Long = 0, val elapsed: Long = 0L)

// Only rely on fresh cellular events after a loss of Wi-Fi. Never replay a
// pre-handover IWLAN result. Check the subscription again before presenting it.
internal fun Identity.stillActive(lines: () -> List<Identity>): Boolean = try {
    this in lines()
} catch (_: ControlError) {
    // SubscriptionManager can temporarily return no list during a handover.
    false
} catch (_: SecurityException) {
    false
}

internal fun Context.voiceReading(id: Identity, event: LiveIms): OfflineReading? {
    if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) !=
        android.content.pm.PackageManager.PERMISSION_GRANTED) return null
    if (event.identity != id || !id.stillActive { activeLines() }) return null
    if (event.bearer != Bearer.CELL || event.registered != true || event.voice != true)
        return OfflineReading(id, event.snapshot(0), event.observedAt, event.order, event.elapsed)
    val phone = getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id.subId)
    val network = try {
        phone?.voiceNetworkType ?: 0
    } catch (_: SecurityException) {
        return null // Permission can be revoked between the check and the Binder call.
    } catch (_: RuntimeException) { 0 }
    return OfflineReading(id, event.snapshot(network), event.observedAt, event.order, event.elapsed)
}

internal fun Context.offlineReading(id: Identity, event: LiveIms?, last: LineState?): OfflineReading? {
    if (event != null && event.accepted(id, last) && ImsEvents.latest.value == event &&
        ImsEvents.attached(id)) return voiceReading(id, event)
    if (!id.stillActive { activeLines() }) return null
    val phone = getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id.subId) ?: return null
    // Some releases expose the subscription-specific read to ordinary apps.
    // Respect platform filtering. The legacy method also returns false on IPC
    // errors, so a negative answer cannot prove lack of registration.
    val positive = try {
        TelephonyManager::class.java.getMethod("isImsRegistered", Integer.TYPE).invoke(phone, id.subId) == true
    } catch (_: ReflectiveOperationException) { false }
      catch (_: SecurityException) { false }
    if (!positive) return null
    return OfflineReading(id, Snapshot(null, null, true), System.currentTimeMillis())
}

// A cellular registration may arrive long before the default network changes.
// Accept only the current listener's event and reject contradictory newer reads.
internal fun LiveIms.accepted(id: Identity, last: LineState?): Boolean {
    if (identity != id || bearer == Bearer.WIFI || (last != null && last.slot != id.slot)) return false
    if (last == null || order > last.voiceOrder) return true
    return bearer == Bearer.CELL && registered == true && voice == true &&
        last.registered == true && last.wifiVoice != true &&
        (last.lteVoice == true || last.nrVoice == true)
}

internal suspend fun readCurrentEvent(
    event: LiveIms, current: () -> LiveIms?, wait: suspend (Long) -> Unit,
    read: suspend () -> OfflineReading?,
): OfflineReading? {
    for (pause in listOf(0L, 400L, 1400L)) {
        if (pause > 0) wait(pause)
        if (current() != event) return null
        val sample = read() ?: continue
        return sample.takeIf { current() == event && it.id == event.identity && it.order == event.order }
    }
    return null
}

internal fun LineState.wifiConfirmed(id: Identity, event: LiveIms?, validated: Long = 0): Boolean {
    if (slot != id.slot) return false
    if (event != null && event.identity == id && event.order > voiceOrder)
        return event.order == validated && event.registered == true && event.bearer == Bearer.WIFI && event.voice == true
    return registered == true && wifiVoice == true
}
