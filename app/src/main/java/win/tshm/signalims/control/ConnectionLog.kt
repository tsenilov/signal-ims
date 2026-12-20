package win.tshm.signalims.control

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Only these public reason codes can be stored, shown or copied.
enum class SetupCause { MISSING_UNKNOWN_APN, USER_AUTHENTICATION, SERVICE_OPTION_NOT_SUBSCRIBED,
    IWLAN_USER_UNKNOWN, ERROR_UNSPECIFIED, OTHER }

enum class SetupRoute(val label: String) { LTE("LTE"), WIFI("Wi-Fi"), LEGACY("3G") }

data class ImsFailure(val at: Long, val route: SetupRoute, val cause: SetupCause, val retryMs: Long? = null) {
    fun encode() = listOf(at, route.name, cause.name, retryMs ?: 0).joinToString(",")
    companion object {
        fun decode(raw: String): ImsFailure? = runCatching {
            val parts = raw.split(',')
            require(parts.size == 4)
            val route = SetupRoute.valueOf(parts[1])
            val at = parts[0].toLong()
            val retry = parts[3].toLong()
            require(at > 0 && retry in 0..604_800_000L && (route == SetupRoute.LTE || retry == 0L))
            ImsFailure(at, route, SetupCause.valueOf(parts[2]), retry.takeIf { it > 0 })
        }.getOrNull()
    }
}

internal data class ConnectionLog(val failures: List<ImsFailure>, val lteSuccess: Long?)
private val radioStamp = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", java.util.Locale.ROOT)

// A setup rejection must follow CONNECTING on this SIM and transport.
// A normal teardown of an established bearer is never a failed switch.
internal fun connectionLog(id: Identity, rows: List<String>, now: LocalDateTime): ConnectionLog {
    val zone = ZoneId.systemDefault()
    val pending = mutableMapOf<SetupRoute, LocalDateTime>()
    val failures = mutableListOf<ImsFailure>()
    val retries = rows.filter { it.startsWith("retry ") }.map { it.split(' ') }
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
        val at = time.atZone(zone).toInstant().toEpochMilli()
        val code = fields[5]
        when (fields[4]) {
            "CONNECTING", "HANDOVERINPROGRESS" -> pending[route] = time
            "CONNECTED" -> if (route == SetupRoute.LTE && code == "NONE") success = at
            "DISCONNECTED" -> {
                if (start == null || time.isBefore(start) || time.isAfter(start.plusMinutes(3)) ||
                    code in listOf("NONE", "LOST_CONNECTION", "NORMAL_RELEASE", "REGULAR_DEACTIVATION")) continue
                val cause = SetupCause.entries.firstOrNull { it.name == code } ?: SetupCause.OTHER
                // The optional radio line has only a slot. Correlate with a
                // unique matching registry event, never use it by itself.
                val delay = if (route != SetupRoute.LTE) null else retries.singleOrNull {
                    it.size == 5 && it[3] == code && it[1] + " " + it[2].substringBefore('.') == radioStamp.format(time)
                }?.get(4)?.toLongOrNull()?.takeIf { it in 1..604_800_000L }
                failures.add(ImsFailure(at, route, cause, delay))
            }
        }
    }
    return ConnectionLog(failures.distinctBy { it.at to it.route }.sortedByDescending { it.at }.take(10), success)
}

internal fun NetworkFindings.recentLteFailures(now: Long): List<ImsFailure> =
    failures.filter { it.route == SetupRoute.LTE && it.at > (lastLteSuccess ?: 0L) && now - it.at in 0..86_400_000L }
