package win.tshm.signalims.control

import com.flyfishxu.kadb.Kadb
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException

// Diagnostic hints only. These must never gate writes or change a carrier profile.
data class NetworkFindings(val noLteVoice: Boolean = false, val wifiUnknown: Boolean = false,
                           val lteAt: Long? = null, val wifiAt: Long? = null) {
    fun forCalls(enabled: Int) = NetworkFindings(noLteVoice && enabled and 1 != 0,
        wifiUnknown && enabled and 2 != 0, lteAt.takeIf { enabled and 1 != 0 },
        wifiAt.takeIf { enabled and 2 != 0 })
    val any get() = noLteVoice || wifiUnknown
}

internal fun isOldFinding(at: Long?, now: Long) = at != null && now - at !in 0L until 600_000L

// Filter on the device. Never transfer raw service states, identifiers from the
// SIM, APN records, cell locations or addresses across the shell boundary.
// LTE is scoped to the current phone section. WLAN history must match both
// the subscription and the slot. Keep the latest matching attempt only.
internal fun networkCommand(id: Identity): String {
    require(id.slot >= 0 && id.subId >= 0)
    return """
        dumpsys -t 3 telephony.registry | sed -nE '
        s/^ *Phone Id=([0-9]+) *$/slot \1/p
        s/^ *mServiceState=.*mDataRegState=0\(IN_SERVICE\).*accessNetworkTechnology=LTE[, }].*LteVopsSupportInfo : +mVopsSupport = ([123]) .*/lte \1/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WLAN, .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/wifi \2 \3 \1 \4 \5/p
        ' | grep -E '^(slot [0-9]+|lte [123]|wifi ${id.slot} ${id.subId} [0-9T:.-]+ [A-Z_]+ [A-Z0-9_]+)$'
    """.trimIndent()
}

internal fun networkFindings(id: Identity, output: String, now: LocalDateTime): NetworkFindings {
    val rows = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    val section = rows.indices.singleOrNull { rows[it] == "slot ${id.slot}" }
    val noVoice = section != null && rows.getOrNull(section + 1) == "lte 3"
    val last = rows.lastOrNull { it.startsWith("wifi ${id.slot} ${id.subId} ") }?.split(' ')
    val rejection = if (last != null && last.size == 6 && last[4] == "DISCONNECTED" &&
        last[5] == "IWLAN_USER_UNKNOWN") try {
            LocalDateTime.parse(last[3]).takeIf {
                val age = Duration.between(it, now)
                !age.isNegative && age <= Duration.ofDays(1)
            }
        } catch (_: java.time.DateTimeException) { null } else null
    val zone = java.time.ZoneId.systemDefault()
    return NetworkFindings(noVoice, rejection != null,
        if (noVoice) now.atZone(zone).toInstant().toEpochMilli() else null,
        rejection?.atZone(zone)?.toInstant()?.toEpochMilli())
}

internal fun Kadb.networkFindings(id: Identity): NetworkFindings = try {
    val read = shell(networkCommand(id))
    if (read.exitCode == 0) networkFindings(id, read.output, LocalDateTime.now()) else NetworkFindings()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    // Older builds and OEMs can omit or restrict the registry. Never infer a refusal.
    NetworkFindings()
}

internal fun Kadb.failureHints(id: Identity, snapshot: Snapshot?): NetworkFindings =
    if (snapshot?.registered == false && (snapshot.volte == true || snapshot.vowifi == true))
        networkFindings(id) else NetworkFindings()
