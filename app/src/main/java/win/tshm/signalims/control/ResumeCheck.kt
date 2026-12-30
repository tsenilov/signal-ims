package win.tshm.signalims.control

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

internal fun sameSubscriptions(known: Map<Int, Identity>, active: List<Identity>): Boolean =
    active.isNotEmpty() && active.size == known.size &&
        active.map { it.slot }.distinct().size == active.size &&
        active.map { it.subId }.distinct().size == active.size && active.all { known[it.subId] == it }

internal const val FRESH_MS = 120_000L
internal const val CACHE_MS = 600_000L
internal const val QUICK_RETURN_MS = 30_000L

// Accept only a complete, unchanged set, including the inactive tab.
// elapsedRealtime includes a screen-off interval, unlike System.nanoTime.
internal fun mayResume(gapMs: Long, now: Long, known: Map<Int, Identity>,
                       active: List<Identity>, lines: Map<Int, LineState>): Boolean {
    if (gapMs !in 0L..QUICK_RETURN_MS || !sameSubscriptions(known, active) || lines.keys != known.keys) return false
    return active.all { id ->
        val row = lines[id.subId] ?: return@all false
        val at = row.settingsAt ?: row.checkedAt ?: return@all false
        row.slot == id.slot && now - at in 0L until CACHE_MS &&
            (row.settingsOrder > 0L || (row.voiceOrder > 0L && row.registered != null)) &&
            row.volte != null && row.vowifi != null &&
            row.blocked == null && !row.pending && !row.profilePending && !row.conflict &&
            row.profileError == null && row.confirmedPolicy != null && row.confirmedPolicy == row.availableVoice
    }
}

// A callback can confirm a route, never a setting. Preserve the full read's
// original time and never extend its lifetime by reopening the application.
internal fun LineState.confirmResume(id: Identity, event: LiveIms, networkType: Int, policy: Int?): LineState? {
    if (event.identity != id || id.slot != slot || registered == null || event.registered != registered ||
        policy == null || policy != confirmedPolicy) return null
    if (registered) {
        val route = event.snapshot(networkType).confirmedVoice
        if (route == 0 || route != Snapshot(volte, vowifi, registered, lteVoice, wifiVoice, nrVoice).confirmedVoice)
            return null
    }
    return copy(previousOnly = false, voiceOrder = maxOf(voiceOrder, event.order))
}

internal fun Context.sameWifi(network: Network): Boolean {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return false
    return cm.activeNetwork == network &&
        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
}

// Failure reasons are fixed labels. Never include a SIM, network or exception message.
internal enum class ResumeReason { CONTINUOUS, AGE, SUBSCRIPTIONS, INCOMPLETE, IN_CALL, POLICY,
    NO_EVENT, ROUTE, HISTORICAL, SUPERSEDED, NETWORK, READ_FAILED, STATE_CHANGED }

internal fun LineState.resumeLine(id: Identity, event: LiveIms?, type: Int, policy: Int?,
                                  now: Long = settingsAt ?: checkedAt ?: 0L): LineState? {
    if (slot != id.slot || policy == null || policy != confirmedPolicy) return null
    val at = settingsAt ?: checkedAt ?: return null
    if (now - at !in 0L until CACHE_MS) return null
    if (now - at > FRESH_MS || registered == null) return copy(previousOnly = true)
    return event?.let { confirmResume(id, it, type, policy) } ?: copy(previousOnly = true)
}

// Even if the settings are historical, a more recent, uninterrupted
// registration must reach the selected SIM, including after a tab switch.
internal fun LineState.keepEvent(id: Identity, event: LiveIms): Boolean =
    event.identity == id && slot == id.slot &&
        (!previousOnly || (event.order > voiceOrder && event.registered != null))

internal fun Context.verifyResume(network: Network, gapMs: Long, known: Map<Int, Identity>,
                                  rows: Map<Int, LineState>, reason: (ResumeReason) -> Unit): Map<Int, LineState>? {
    fun reject(value: ResumeReason): Nothing? { reason(value); return null }
    if (!sameWifi(network)) return reject(ResumeReason.NETWORK)
    val active = activeLines()
    val now = System.currentTimeMillis()
    if (gapMs !in 0L..QUICK_RETURN_MS || rows.values.any { row -> (row.settingsAt ?: row.checkedAt)?.let { now - it !in 0L until CACHE_MS } == true })
        return reject(ResumeReason.AGE)
    if (!sameSubscriptions(known, active)) return reject(ResumeReason.SUBSCRIPTIONS)
    if (!mayResume(gapMs, now, known, active, rows)) return reject(ResumeReason.INCOMPLETE)
    if (!idle()) return reject(ResumeReason.IN_CALL)
    val boundary = ImsEvents.stoppedAt
    val ids = known.values.toSet()
    // A listener can have been released while hidden. Try the ordinary
    // framework API only. A missing permission never starts ADB.
    for (id in ids) {
        if (!ImsEvents.visible || ImsEvents.stoppedAt != boundary) return reject(ResumeReason.STATE_CHANGED)
        if (!ImsEvents.attached(id)) try {
            ImsEvents.attach(this, id)
        } catch (_: RuntimeException) { /* Keep the previous reading. */ }
    }
    val events = ImsEvents.retainedEvents(ids)
    val phone = getSystemService(android.telephony.TelephonyManager::class.java)
    val updated = rows.mapValues { (subId, row) ->
        val id = known.getValue(subId)
        val event = events[id]
        val type = if (event?.bearer == Bearer.CELL) try {
            phone?.createForSubscriptionId(subId)?.voiceNetworkType ?: 0
        } catch (_: SecurityException) { 0 } else 0
        val policy = voicePolicy(subId)
        val result = row.resumeLine(id, event, type, policy.confirmed, now) ?: return reject(ResumeReason.POLICY)
        if (result.previousOnly) reason(when {
            now - requireNotNull(row.settingsAt ?: row.checkedAt) > FRESH_MS -> ResumeReason.HISTORICAL
            event == null -> ResumeReason.NO_EVENT
            else -> ResumeReason.ROUTE
        })
        result.copy(nrMode = policy.nrMode)
    }
    if (!sameWifi(network)) return reject(ResumeReason.NETWORK)
    if (!mayResume(gapMs, System.currentTimeMillis(), known, activeLines(), rows) ||
        !ImsEvents.visible || ImsEvents.stoppedAt != boundary) return reject(ResumeReason.STATE_CHANGED)
    val confirmed = ImsEvents.confirmContinuity(events.filter { (id, event) ->
        updated.getValue(id.subId).keepEvent(id, event)
    }, boundary)
    return updated.mapValues { (subId, result) ->
        if (result.previousOnly || known[subId] in confirmed) result
        else {
            reason(ResumeReason.SUPERSEDED)
            rows.getValue(subId).copy(previousOnly = true)
        }
    }
}

// Main dispatcher only. Track the launch read, never a manual action, an
// established session, or the replacement itself. A pause can race join().
internal class InterruptedStartup {
    private var initial: kotlinx.coroutines.Job? = null
    private var pending = false
    private var pauseNumber = 0L

    fun track(job: kotlinx.coroutines.Job?) { initial = job }

    fun pause(connected: Boolean) {
        pauseNumber++
        if (!connected && initial?.isActive == true) pending = true
    }

    fun discard() {
        initial = null
        pending = false
    }

    suspend fun resume(eligible: () -> Boolean, retry: () -> Unit) {
        if (!pending) return
        val job = initial ?: return
        val whenRequested = pauseNumber
        job.join()
        if (whenRequested != pauseNumber || initial !== job) return
        discard()
        if (job.isCancelled && eligible()) retry()
    }
}
