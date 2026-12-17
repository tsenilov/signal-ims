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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// No phone number, IMS URI or disconnect reason is retained. A radio type alone
// never establishes IMS registration or a voice capability.
internal enum class Bearer { CELL, WIFI, OTHER }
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

internal data class EventRequest(val id: Identity?, val key: String = UUID.randomUUID().toString())

// A short, one-use request from our own foreground controller. No permissions,
// subscription IDs or profile commands are accepted from instrumentation arguments.
internal object EventRequests {
    private val pending = AtomicReference<EventRequest?>()
    fun <T> submit(id: Identity?, invoke: (String) -> T): T {
        val request = EventRequest(id)
        check(pending.compareAndSet(null, request))
        return try { invoke(request.key) } finally { pending.compareAndSet(request, null) }
    }
    fun take(key: String): EventRequest? {
        val request = pending.get() ?: return null
        return request.takeIf { it.key == key && pending.compareAndSet(it, null) }
    }
}

internal fun eventCommand(key: String): String {
    require(UUID.fromString(key).toString() == key)
    return "am instrument -w --no-restart -e observe $key win.tshm.signalims/.control.ProfileInstrumentation"
}

// The framework sends updates without a polling service or a live ADB socket.
// Keep at most one pair of callbacks. Ignore late events from a different SIM.
internal object ImsEvents {
    private val data = MutableStateFlow<LiveIms?>(null)
    val latest = data.asStateFlow()
    @Volatile private var current: Listener? = null
    @Volatile private var wanted: Identity? = null

    fun select(id: Identity?) {
        wanted = id
        // Returning before asynchronous unregister completes must request a new
        // registration snapshot. A retired listener must never publish again.
        current?.takeIf { it.id != id }?.retired = true
        if (data.value?.identity != id) data.value = null
    }
    fun attached(id: Identity?): Boolean {
        val listener = current ?: return id == null
        return listener.id == id && listener.enabled && !listener.retired
    }
    fun accepts(id: Identity?) = wanted == id

    @Synchronized private fun publish(source: Listener) {
        if (current !== source || !source.enabled || source.retired || wanted != source.id) return
        val stamp = VoiceStamp()
        data.value = LiveIms(source.id, source.registered, source.bearer, source.voice, stamp.at, stamp.order)
    }

    @SuppressLint("MissingPermission")
    @Synchronized fun attach(app: Context, id: Identity?): Boolean {
        if (wanted != id) return false
        if (attached(id)) return true
        current?.let { it.close() }
        current = null
        data.value = null
        if (id == null) return true
        if (id !in app.activeLines()) return false
        val manager = app.getSystemService(ImsManager::class.java)?.getImsMmTelManager(id.subId)
            ?: return false
        val listener = Listener(id, manager)
        current = listener
        try {
            manager.registerImsRegistrationCallback(app.mainExecutor, listener.registration)
            listener.enabled = true
            try {
                manager.registerMmTelCapabilityCallback(app.mainExecutor, listener.capability)
                listener.hasCapability = true
            } catch (_: Exception) { /* Registration is useful on its own. */ }
            return true
        } catch (e: Exception) {
            current = null
            throw e
        }
    }

    private class Listener(val id: Identity, val manager: ImsMmTelManager) {
        @Volatile var enabled = false
        @Volatile var retired = false
        var hasCapability = false
        var registered: Boolean? = null
        var bearer: Bearer? = null
        var voice: Boolean? = null

        private fun record(active: Boolean?, network: Bearer? = null) {
            // The capability may arrive before the first registration, but a
            // confirmed capability on a previous transport cannot be reused.
            if (active != true || (bearer != null && network != bearer)) voice = null
            registered = active
            bearer = network
            publish(this)
        }
        val registration = object : RegistrationManager.RegistrationCallback() {
            override fun onRegistered(attributes: ImsRegistrationAttributes) {
                val route = when {
                    attributes.attributeFlags and ImsRegistrationAttributes.ATTR_EPDG_OVER_CELL_INTERNET != 0 -> Bearer.OTHER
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
                voice = capabilities.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VOICE)
                publish(this@Listener)
            }
        }

        @SuppressLint("MissingPermission")
        fun close() {
            retired = true
            try {
                if (enabled) manager.unregisterImsRegistrationCallback(registration)
                enabled = false
            } finally {
                if (hasCapability) manager.unregisterMmTelCapabilityCallback(capability)
                hasCapability = false
            }
        }
    }
}

internal data class OfflineReading(val id: Identity, val snapshot: Snapshot, val at: Long, val order: Long = 0)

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
    if (event.identity != id || !id.stillActive { activeLines() }) return null
    val phone = getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id.subId)
    val network = try { phone?.voiceNetworkType ?: 0 } catch (_: RuntimeException) { 0 }
    return OfflineReading(id, event.snapshot(network), event.observedAt, event.order)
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
