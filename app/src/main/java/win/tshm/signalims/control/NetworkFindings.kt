package win.tshm.signalims.control

import com.flyfishxu.kadb.Kadb
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException

// Diagnostic hints only. These must never gate writes or change a carrier profile.
internal data class NetworkFindings(val noLteVoice: Boolean = false, val wifiUnknown: Boolean = false) {
    fun forCalls(enabled: Int) = NetworkFindings(noLteVoice && enabled and 1 != 0,
        wifiUnknown && enabled and 2 != 0)
    val any get() = noLteVoice || wifiUnknown
}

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
    val unknown = last != null && last.size == 6 && last[4] == "DISCONNECTED" &&
        last[5] == "IWLAN_USER_UNKNOWN" && try {
            val age = Duration.between(LocalDateTime.parse(last[3]), now)
            !age.isNegative && age <= Duration.ofMinutes(10)
        } catch (_: java.time.DateTimeException) { false }
    return NetworkFindings(noVoice, unknown)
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
