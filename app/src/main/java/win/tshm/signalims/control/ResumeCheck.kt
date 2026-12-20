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
    return copy(voiceOrder = maxOf(voiceOrder, event.order))
}

internal fun Context.sameWifi(network: Network): Boolean {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return false
    return cm.activeNetwork == network &&
        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
}

internal suspend fun Context.verifyResume(network: Network, gapMs: Long, known: Map<Int, Identity>,
                                         rows: Map<Int, LineState>): Map<Int, LineState>? {
    if (!sameWifi(network) || !mayResume(gapMs, System.currentTimeMillis(), known, activeLines(), rows)) return null
    val boundary = ImsEvents.stoppedAt
    val ids = known.values.toSet()
    if (!idle()) return null
    for (id in ids) {
        if (!ImsEvents.visible || !ImsEvents.attach(this, id)) return null
    }
    val events = ImsEvents.currentOrAwait(ids) ?: return null
    val phone = getSystemService(android.telephony.TelephonyManager::class.java)
    val updated = rows.mapValues { (subId, row) ->
        val id = known.getValue(subId)
        val event = events.getValue(id)
        val type = if (event.bearer == Bearer.CELL)
            phone?.createForSubscriptionId(subId)?.voiceNetworkType ?: 0 else 0
        val policy = voicePolicy(subId)
        row.confirmResume(id, event, type, policy.confirmed)?.copy(nrMode = policy.nrMode) ?: return null
    }
    if (!sameWifi(network) || !mayResume(gapMs, System.currentTimeMillis(), known, activeLines(), rows) ||
        !ImsEvents.confirmContinuity(events, boundary)) return null
    return updated
}
