package win.tshm.signalims.control

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

internal fun sameSubscriptions(known: Map<Int, Identity>, active: List<Identity>): Boolean =
    active.isNotEmpty() && active.size == known.size &&
        active.map { it.slot }.distinct().size == active.size &&
        active.map { it.subId }.distinct().size == active.size && active.all { known[it.subId] == it }

// Accept only a complete, unchanged set, including the inactive tab.
// elapsedRealtime includes a screen-off interval, unlike System.nanoTime.
internal fun mayResume(gapMs: Long, now: Long, known: Map<Int, Identity>,
                       active: List<Identity>, lines: Map<Int, LineState>): Boolean {
    if (gapMs !in 0L..30_000L || !sameSubscriptions(known, active) || lines.keys != known.keys) return false
    return active.all { id ->
        val row = lines[id.subId] ?: return@all false
        row.slot == id.slot && row.checkedAt != null &&
            now - row.checkedAt in 0L..120_000L && row.voiceOrder > 0L &&
            row.volte != null && row.vowifi != null && row.registered != null &&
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
    NO_EVENT, ROUTE, SUPERSEDED, NETWORK, READ_FAILED, STATE_CHANGED }

internal fun LineState.resumeLine(id: Identity, event: LiveIms?, type: Int, policy: Int?): LineState? {
    if (slot != id.slot || policy == null || policy != confirmedPolicy) return null
    return event?.let { confirmResume(id, it, type, policy) } ?: copy(previousOnly = true)
}

internal fun Context.verifyResume(network: Network, gapMs: Long, known: Map<Int, Identity>,
                                  rows: Map<Int, LineState>, reason: (ResumeReason) -> Unit): Map<Int, LineState>? {
    fun reject(value: ResumeReason): Nothing? { reason(value); return null }
    if (!sameWifi(network)) return reject(ResumeReason.NETWORK)
    val active = activeLines()
    val now = System.currentTimeMillis()
    if (gapMs !in 0L..30_000L || rows.values.any { it.checkedAt != null && now - it.checkedAt !in 0L..120_000L })
        return reject(ResumeReason.AGE)
    if (!sameSubscriptions(known, active)) return reject(ResumeReason.SUBSCRIPTIONS)
    if (!mayResume(gapMs, now, known, active, rows)) return reject(ResumeReason.INCOMPLETE)
    if (!idle()) return reject(ResumeReason.IN_CALL)
    val boundary = ImsEvents.stoppedAt
    val ids = known.values.toSet()
    // Missing callbacks do not warrant a shell. Normal reads can attach privileged
    // listeners later, on their existing connection.
    val events = ImsEvents.retainedEvents(ids)
    val phone = getSystemService(android.telephony.TelephonyManager::class.java)
    val updated = rows.mapValues { (subId, row) ->
        val id = known.getValue(subId)
        val event = events[id]
        val type = if (event?.bearer == Bearer.CELL) try {
            phone?.createForSubscriptionId(subId)?.voiceNetworkType ?: 0
        } catch (_: SecurityException) { 0 } else 0
        val policy = voicePolicy(subId)
        val result = row.resumeLine(id, event, type, policy.confirmed) ?: return reject(ResumeReason.POLICY)
        if (result.previousOnly) reason(if (event == null) ResumeReason.NO_EVENT else ResumeReason.ROUTE)
        result.copy(nrMode = policy.nrMode)
    }
    if (!sameWifi(network)) return reject(ResumeReason.NETWORK)
    if (!mayResume(gapMs, System.currentTimeMillis(), known, activeLines(), rows) ||
        !ImsEvents.visible || ImsEvents.stoppedAt != boundary) return reject(ResumeReason.STATE_CHANGED)
    val confirmed = ImsEvents.confirmContinuity(events.filterKeys { !updated.getValue(it.subId).previousOnly }, boundary)
    return updated.mapValues { (subId, result) ->
        if (result.previousOnly || known[subId] in confirmed) result
        else {
            reason(ResumeReason.SUPERSEDED)
            rows.getValue(subId).copy(previousOnly = true)
        }
    }
}
