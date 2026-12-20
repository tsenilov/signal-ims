package win.tshm.signalims.control

import com.flyfishxu.kadb.Kadb
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException

// Diagnostic hints only. These must never gate writes or change a carrier profile.
data class NetworkFindings(val noLteVoice: Boolean = false, val wifiUnknown: Boolean = false,
                           val lteAt: Long? = null, val wifiAt: Long? = null,
                           val lteSupported: Boolean = false,
                           val failures: List<ImsFailure> = emptyList(),
                           val lastLteSuccess: Long? = null) {
    fun forCalls(enabled: Int) = NetworkFindings(noLteVoice && enabled and 1 != 0,
        wifiUnknown && enabled and 2 != 0, lteAt.takeIf { enabled and 1 != 0 },
        wifiAt.takeIf { enabled and 2 != 0 },
        lteSupported && enabled and 1 != 0, failures.filter { enabled and (if (it.route == SetupRoute.WIFI) 2 else 1) != 0 },
        lastLteSuccess.takeIf { enabled and 1 != 0 })

    // A later Wi-Fi registration supersedes live errors, not an earlier LTE attempt.
    fun historyOnly() = NetworkFindings(lteSupported = lteSupported, failures = failures,
        lastLteSuccess = lastLteSuccess)
    val any get() = noLteVoice || wifiUnknown
}

internal fun isOldFinding(at: Long?, now: Long) = at != null && now - at !in 0L until 600_000L

// Filter on the device. Never transfer raw service states, identifiers from the
// SIM, APN records, cell locations or addresses across the shell boundary.
// LTE support is scoped to the current phone section. Transport events
// must match both the subscription and slot. Only the time, cause and
// delay of IMS setup failures can leave the filtered radio buffer.
internal fun networkCommand(id: Identity): String {
    require(id.slot >= 0 && id.subId >= 0)
    return """
        rows=$(dumpsys -t 3 telephony.registry | sed -nE '
        s/^ *Phone Id=([0-9]+) *$/slot \1/p
        s/^ *mServiceState=.*mDataRegState=0\(IN_SERVICE\).*accessNetworkTechnology=LTE[, }].*LteVopsSupportInfo : +mVopsSupport = ([123]) .*/lte \1/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WLAN, .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/wifi \2 \3 \1 \4 \5/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WWAN, .*network type: LTE, .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/cell \2 \3 \1 \4 \5/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WWAN, .*network type: (HSPA[+]?|HSDPA|HSUPA|UMTS|HSPAP), .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/legacy \2 \3 \1 \4 \6/p
        ' | grep -E '^(slot [0-9]+|lte [123]|(wifi|cell|legacy) ${id.slot} ${id.subId} [0-9T:.-]+ [A-Z_]+ [A-Z0-9_]+)$' | tail -80)
        printf '%s\n' "${'$'}rows"
        if printf '%s\n' "${'$'}rows" | grep -q '^cell .* DISCONNECTED '; then
          logcat -b radio -d -t 12000 -v time -s DNC-${id.slot}:D 2>/dev/null |
          sed -nE 's/^([0-9-]+ [0-9:.]+).*onDataNetworkSetupDataFailed: \[DataNetwork: DN-[0-9]+-C, ims, .*cause=([A-Z_0-9]+).*retryDelayMillis=([0-9]+)ms.*/retry \1 \2 \3/p' |
          grep -E '^retry [0-9-]+ [0-9:.]+ [A-Z_0-9]+ [0-9]+$' | tail -12
        fi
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
    val events = connectionLog(id, rows, now)
    return NetworkFindings(noVoice, rejection != null,
        if (noVoice) now.atZone(zone).toInstant().toEpochMilli() else null,
        rejection?.atZone(zone)?.toInstant()?.toEpochMilli(),
        section != null && rows.getOrNull(section + 1) == "lte 2", events.failures, events.lteSuccess)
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
    if (snapshot != null && (snapshot.volte == true || snapshot.vowifi == true))
        networkFindings(id) else NetworkFindings()
