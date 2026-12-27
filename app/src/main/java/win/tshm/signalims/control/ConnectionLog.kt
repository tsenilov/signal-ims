package win.tshm.signalims.control

import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Only these public reason codes can be stored, shown or copied.
enum class SetupCause { MISSING_UNKNOWN_APN, USER_AUTHENTICATION, SERVICE_OPTION_NOT_SUBSCRIBED,
    IWLAN_USER_UNKNOWN, ERROR_UNSPECIFIED, OTHER }

enum class SetupRoute(val label: String) { LTE("LTE"), WIFI("Wi-Fi"), LEGACY("3G"), WIFI_TO_CELL("Wi-Fi → WWAN") }

internal val mobileAttempts = setOf(SetupRoute.LTE, SetupRoute.WIFI_TO_CELL)

data class ImsFailure(val at: Long, val route: SetupRoute, val cause: SetupCause, val retryMs: Long? = null) {
    fun encode() = listOf(at, route.name, cause.name, retryMs ?: 0).joinToString(",")
    companion object {
        fun decode(raw: String): ImsFailure? = runCatching {
            val parts = raw.split(',')
            require(parts.size == 4)
            val route = SetupRoute.valueOf(parts[1])
            val at = parts[0].toLong()
            val retry = parts[3].toLong()
            require(at > 0 && retry in 0..604_800_000L && (route in mobileAttempts || retry == 0L))
            ImsFailure(at, route, SetupCause.valueOf(parts[2]), retry.takeIf { it > 0 })
        }.getOrNull()
    }
}

internal data class ConnectionLog(val failures: List<ImsFailure>, val lteSuccess: Long?,
                                  val needsSetup: Boolean, val latestNeedsSetup: Boolean)
private val radioStamp = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)

private data class Attempt(val time: LocalDateTime, val handover: Boolean,
                           val suspended: Rejection? = null)
private data class Rejection(val time: LocalDateTime, val route: SetupRoute, val code: String)

private fun Rejection.matchesRadio(row: List<String>): Boolean {
    if (row.size != 5 || route !in mobileAttempts || row[3] != code ||
        row[0] != (if (route == SetupRoute.LTE) "retry" else "handover")) return false
    val stamp = row[1] + " " + row[2]
    // The two buffers can straddle a second, day or year boundary.
    val base = time.withNano(time.nano / 1_000_000 * 1_000_000)
    val fraction = row[2].substringAfter('.', "").toIntOrNull()?.takeIf { it in 0..999 } ?: return false
    val offset = fraction - base.nano / 1_000_000
    return listOf(offset, offset - 1000, offset + 1000).any {
        it in -250..250 && radioStamp.format(base.plusNanos(it * 1_000_000L)) == stamp
    }
}

// Only the registry establishes a failure. Either source of delay must
// match a single confirmed attempt without creating another event.
private fun Rejection.delay(candidates: List<List<String>>, attempts: List<Rejection>,
                            setup: List<SetupDelay>): Long? {
    if (candidates.isEmpty() && route == SetupRoute.LTE) {
        val record = setup.singleOrNull { it.matches(this) } ?: return null
        return record.delay.takeIf { attempts.count(record::matches) == 1 }
    }
    val radio = candidates.singleOrNull() ?: return null
    if (attempts.count { it.route == route && it.matchesRadio(radio) } != 1) return null
    return radio[4].toLongOrNull()?.takeIf { it in 1..604_800_000L }
}

// TelephonyDebugService includes the full local date and subscription ID.
private data class SetupDelay(val time: LocalDateTime, val cause: SetupCause, val delay: Long) {
    fun matches(event: Rejection) = event.route == SetupRoute.LTE && event.code == cause.name &&
        Duration.between(time, event.time).abs() <= Duration.ofMillis(250)
}

internal val setupCauses = SetupCause.entries.filter { it != SetupCause.OTHER && it != SetupCause.IWLAN_USER_UNKNOWN }

private fun setupDelay(id: Identity, row: String): SetupDelay? {
    val fields = row.split(' ')
    if (fields.size != 5 || fields[0] != "setup" || fields[1] != id.subId.toString()) return null
    val time = runCatching { LocalDateTime.parse(fields[2]) }.getOrNull() ?: return null
    val cause = setupCauses.find { it.name == fields[3] } ?: return null
    val delay = fields[4].toLongOrNull()?.takeIf { it in 1..604_800_000L } ?: return null
    return SetupDelay(time, cause, delay)
}

internal fun connectionLog(id: Identity, rows: List<String>, now: LocalDateTime): ConnectionLog {
    val setup = rows.mapNotNull { setupDelay(id, it) }
    val zone = ZoneId.systemDefault()
    val pending = mutableMapOf<SetupRoute, Attempt>()
    val failures = mutableListOf<Rejection>()
    val retries = rows.filter { it.startsWith("retry ") || it.startsWith("handover ") }.map { it.split(' ') }
    var success: Long? = null
    for (row in rows) {
        val fields = row.split(' ')
        if (fields.size != 6 || fields[1] != id.slot.toString() || fields[2] != id.subId.toString()) continue
        val route = when (fields[0]) {
            "wifi" -> SetupRoute.WIFI
            "cell" -> SetupRoute.LTE
            "legacy" -> SetupRoute.LEGACY
            else -> continue
        }
        val start = pending.remove(route)
        val time = runCatching { LocalDateTime.parse(fields[3]) }.getOrNull() ?: continue
        if (time.isAfter(now) || time.isBefore(now.minusDays(1))) continue
        val state = fields[4]
        val code = fields[5]
        if (state == "CONNECTING" || state == "HANDOVERINPROGRESS") {
            if (code == "NONE") pending[route] = Attempt(time, state == "HANDOVERINPROGRESS")
            continue
        }
        if (state == "CONNECTED" && route == SetupRoute.LTE && code == "NONE")
            success = time.atZone(zone).toInstant().toEpochMilli()
        if (start == null || time.isBefore(start.time) || time.isAfter(start.time.plusMinutes(3)) ||
            code in listOf("NONE", "LOST_CONNECTION", "NORMAL_RELEASE", "REGULAR_DEACTIVATION")) continue
        // A suspended source can report the error before returning to CONNECTED.
        // Require confirmation on the same route, and anchor retry timing to the first error.
        val suspended = start.suspended
        if (suspended != null && (time < suspended.time || code != suspended.code)) continue
        if (state == "SUSPENDED" && start.handover) {
            pending[route] = start.copy(suspended = suspended ?: Rejection(time, route, code))
            continue
        }
        // Android reports a rejected handover as CONNECTED on the *source*.
        // WWAN alone does not establish a specific mobile radio technology.
        val target = when {
            !start.handover && state == "DISCONNECTED" -> route
            start.handover && state == "CONNECTED" && route == SetupRoute.WIFI -> SetupRoute.WIFI_TO_CELL
            start.handover && state == "CONNECTED" && route == SetupRoute.LTE -> SetupRoute.WIFI
            else -> continue
        }
        failures.add(Rejection(suspended?.time ?: time, target, code))
    }
    val events = failures.map { failure ->
        val cause = SetupCause.entries.firstOrNull { it.name == failure.code } ?: SetupCause.OTHER
        val candidates = retries.filter(failure::matchesRadio)
        val event = ImsFailure(failure.time.atZone(zone).toInstant().toEpochMilli(), failure.route, cause,
            failure.delay(candidates, failures, setup))
        // Ambiguous or invalid radio entries block enrichment even when retryMs is null.
        val missing = candidates.isEmpty() && event.route == SetupRoute.LTE && cause in setupCauses && event.retryMs == null
        event to missing
    }.distinctBy { it.first.at to it.first.route }.sortedByDescending { it.first.at }.take(10)
    // Older failures can still be enriched for history. Only a genuinely
    // missing delay on the newest unresolved attempt can bypass the cache.
    val latest = events.firstOrNull { it.first.route in mobileAttempts }
    return ConnectionLog(events.map { it.first }, success, events.any { it.second },
        latest != null && latest.second && latest.first.at > (success ?: 0L))
}

internal fun NetworkFindings.recentLteFailures(now: Long): List<ImsFailure> =
    failures.filter { it.route in mobileAttempts && it.at > (lastLteSuccess ?: 0L) && now - it.at in 0..86_400_000L }
