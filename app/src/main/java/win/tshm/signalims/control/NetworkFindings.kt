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
                           val lastLteSuccess: Long? = null,
                           val retryLookupPending: Boolean = false,
                           val historyAt: Long? = null,
                           val historyUnavailable: Boolean = false) {
    fun forCalls(enabled: Int) = NetworkFindings(noLteVoice && enabled and 1 != 0,
        wifiUnknown && enabled and 2 != 0, lteAt.takeIf { enabled and 1 != 0 },
        wifiAt.takeIf { enabled and 2 != 0 },
        lteSupported && enabled and 1 != 0, failures.filter { enabled and (if (it.route == SetupRoute.WIFI) 2 else 1) != 0 },
        lastLteSuccess.takeIf { enabled and 1 != 0 }, retryLookupPending && enabled and 1 != 0, historyAt, historyUnavailable)

    // A later Wi-Fi registration supersedes live errors, not an earlier LTE attempt.
    fun historyOnly() = NetworkFindings(lteSupported = lteSupported, failures = failures,
        lastLteSuccess = lastLteSuccess, retryLookupPending = retryLookupPending, historyAt = historyAt,
        historyUnavailable = historyUnavailable)
    val any get() = noLteVoice || wifiUnknown
}

internal fun isOldFinding(at: Long?, now: Long) = at != null && now - at !in 0L until 600_000L

// Filter on the device. Never transfer raw service states, identifiers from the
// SIM, APN records, cell locations or addresses across the shell boundary.
// LTE support is scoped to the current phone section. Transport events
// must match both the subscription and slot. Only the time, cause and
// delay of IMS setup failures can leave the filtered radio buffer.
internal fun networkCommand(id: Identity): String = networkCommand(listOf(id))

// Read the expensive registry once per session, even on dual SIM. Filter by
// both identifiers before limiting each line, keeping the slot headers intact.
internal fun networkCommand(ids: List<Identity>): String {
    require(ids.isNotEmpty() && ids.all { it.slot >= 0 && it.subId >= 0 })
    require(ids.distinctBy { it.slot }.size == ids.size)
    val selected = ids.joinToString("|") { "${it.slot} ${it.subId}" }
    // Only these terminal states can generate a mobile retry in connectionLog.
    // Keep every event for parsing, including suspended and ambiguous attempts.
    val collect = ids.joinToString("\n") { id -> """
        events_${id.slot}=$(printf '%s\n' "${'$'}rows" | grep -E '^(wifi|cell|legacy) ${id.slot} ${id.subId} ' | tail -80)
        eligible_${id.slot}=0
        if printf '%s\n' "${'$'}events_${id.slot}" | grep -E '^(cell .* DISCONNECTED|wifi .* CONNECTED) ' |
              grep -Evq ' (NONE|LOST_CONNECTION|NORMAL_RELEASE|REGULAR_DEACTIVATION)$'; then
          eligible_${id.slot}=1
          set -- "${'$'}@" DNC-${id.slot}:D DRM-${id.slot}:D
        fi
    """.trimIndent() }
    val emit = ids.joinToString("\n") { id -> """
        echo 'line ${id.slot} ${id.subId}'
        printf '%s\n' "${'$'}events_${id.slot}"
        if [ "${'$'}eligible_${id.slot}" = 1 ]; then
          printf '%s\n' "${'$'}radio" | sed -nE 's/^${id.slot} ((retry|handover) [0-9-]+ [0-9:.]+ [A-Z_0-9]+ -?[0-9]+)$/\1/p' | tail -80
        fi
    """.trimIndent() }
    return """
        rows=$({ dumpsys -t 3 telephony.registry && echo 'registry-complete'; } |
        grep -F -e 'registry-complete' -e 'DUMP TIMEOUT' -e 'Failure while dumping the service:' -e 'Phone Id=' -e 'mServiceState=' -e 'notifyDataConnectionForSubscriber:' |
        sed -nE '
        /DUMP TIMEOUT/q
        /Failure while dumping the service:/q
        /^registry-complete$/p
        s/^ *Phone Id=([0-9]+) *$/slot \1/p
        s/^ *mServiceState=.*mDataRegState=0\(IN_SERVICE\).*accessNetworkTechnology=LTE[, }].*LteVopsSupportInfo : +mVopsSupport = ([123]) .*/lte \1/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WLAN, .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/wifi \2 \3 \1 \4 \5/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WWAN, .*network type: LTE, .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/cell \2 \3 \1 \4 \5/p
        s/^ *([0-9T:.-]+) - notifyDataConnectionForSubscriber: phoneId=([0-9]+) subId=([0-9]+) +state: ([A-Z_]+), transport: WWAN, .*network type: (HSPA[+]?|HSDPA|HSUPA|UMTS|HSPAP), .*APN Setting: \[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*fail cause: ([A-Z_0-9]+).*/legacy \2 \3 \1 \4 \6/p
        ' | grep -E '^(registry-complete|slot [0-9]+|lte [123]|(wifi|cell|legacy) ($selected) [0-9T:.-]+ [A-Z_]+ [A-Z0-9_]+)$')
        printf '%s\n' "${'$'}rows" | tail -1 | grep -qx registry-complete || exit 1
        printf '%s\n' "${'$'}rows" | grep -E '^(slot|lte) '
        set --
    """.trimIndent() + "\n" + collect + "\n" + """
        radio=''
        if [ "${'$'}#" -gt 0 ]; then
          radio=$(logcat -b radio -d -t 48000 -v time -s "${'$'}@" 2>/dev/null |
          grep -F -e 'onDataNetworkSetupDataFailed:' -e 'onEvaluateDataHandoverRetry:' |
          sed -nE '
          s/^([0-9-]+ [0-9:.]+) [A-Z]\/(DNC|DRM)-([0-9]+) *\([^)]*\):.*onDataNetworkSetupDataFailed: \[DataNetwork: DN-[0-9]+-C, ims, .*cause=([A-Z_0-9]+).*retryDelayMillis=(-?[0-9]+)ms.*/\3 retry \1 \4 \5/p
          s/^([0-9-]+ [0-9:.]+) [A-Z]\/(DNC|DRM)-([0-9]+) *\([^)]*\):.*onEvaluateDataHandoverRetry: .*[^a-zA-Z0-9_]ims[, }].*cause=([A-Z_0-9]+).*retryDelayMillis=(-?[0-9]+)ms.*/\3 handover \1 \4 \5/p')
        fi
    """.trimIndent() + "\n" + emit
}

internal fun networkFindings(id: Identity, output: String, now: LocalDateTime,
                             initialScan: Boolean = false,
                             onMissingSetup: (Identity) -> Unit = {}): NetworkFindings {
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
    if (events.needsSetup) onMissingSetup(id)
    return NetworkFindings(noVoice, rejection != null,
        if (noVoice) now.atZone(zone).toInstant().toEpochMilli() else null,
        rejection?.atZone(zone)?.toInstant()?.toEpochMilli(),
        section != null && rows.getOrNull(section + 1) == "lte 2", events.failures, events.lteSuccess,
        retryLookupPending = initialScan && events.latestNeedsSetup)
}

internal fun splitFindings(ids: List<Identity>, output: String, now: LocalDateTime,
                           initialScan: Boolean = false,
                           onMissingSetup: (Identity) -> Unit = {}): Map<Identity, NetworkFindings> {
    val rows = output.lines()
    val headers = rows.takeWhile { !it.startsWith("line ") }
    return ids.associateWith { id ->
        val marker = "line ${id.slot} ${id.subId}"
        val selected = rows.dropWhile { it != marker }.drop(1).takeWhile { !it.startsWith("line ") }
        networkFindings(id, (headers + selected).joinToString("\n"), now, initialScan, onMissingSetup)
    }
}

// A single request for all affected SIMs. Keep profiles, network requests and
// identifiers other than the selected subscription IDs inside the shell.
internal fun setupRetryCommand(ids: List<Identity>): String {
    require(ids.isNotEmpty() && ids.all { it.subId >= 0 })
    val subs = ids.joinToString("|") { it.subId.toString() }
    val causes = setupCauses.joinToString("|") { it.name }
    return """
        { dumpsys -t 2 activity service com.android.phone/.TelephonyDebugService 2>/dev/null &&
          echo 'setup-complete'; } |
        grep -F -e ' - onEvaluateDataSetupRetry: ' -e 'setup-complete' -e 'DUMP TIMEOUT' -e 'Failure while dumping the service:' |
        sed -nE '
        /DUMP TIMEOUT/q
        /Failure while dumping the service:/q
        /^setup-complete$/p
        /mSubId.*mSubId/d
        s/^ *([0-9T:.-]+) - onEvaluateDataSetupRetry: \[DataProfile=\[ApnSetting\] [^,]*, [0-9]+, [^,]*, ims, .*\], transport=WWAN, cause=($causes)\(0x[0-9a-fA-F]+\), retryDelayMillis=([0-9]+)ms, \[NetworkRequestList: size=1, leading by .*Specifier: <TelephonyNetworkSpecifier \[mSubId = ($subs)\]>.*/setup \4 \1 \2 \3/p'
    """.trimIndent()
}

internal fun readFindings(ids: List<Identity>, now: () -> LocalDateTime,
                          startedAt: Long = monotonicMs(), clock: () -> Long = ::monotonicMs,
                          initialScan: Boolean = true, read: (String) -> String?): Map<Identity, NetworkFindings> {
    if (ids.isEmpty()) return emptyMap()
    val output = read(networkCommand(ids)) ?: return emptyMap()
    val observed = now()
    val historyAt = System.currentTimeMillis()
    val missing = mutableListOf<Identity>()
    val primary = splitFindings(ids, output, observed, initialScan) { missing.add(it) }
        .mapValues { it.value.copy(historyAt = historyAt) }
    if (missing.isEmpty()) return primary

    // A truncated dump can hide a second matching record. Never use partial
    // output. Retry a failed read once on the same connection, within budget.
    fun lookup(): String? {
        val result = try {
            read(setupRetryCommand(missing))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        val rows = result.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (rows.lastOrNull() != "setup-complete") return null
        return rows.filter { it.startsWith("setup ") }.joinToString("\n")
    }
    fun hasTime() = clock() - startedAt < 8_000L
    var setup = if (hasTime()) lookup() else null
    if (setup == null && hasTime()) setup = lookup()
    return if (setup.isNullOrEmpty()) primary else
        primary + splitFindings(missing, "$setup\n$output", observed, initialScan)
            .mapValues { it.value.copy(historyAt = historyAt) }
}

internal fun Kadb.scanFindings(ids: List<Identity>, startedAt: Long = monotonicMs(),
                               initialScan: Boolean = true, checkpoint: () -> Unit = {}): Map<Identity, NetworkFindings> = try {
    var slots = emptySet<String>()
    readFindings(ids, { LocalDateTime.now() }, startedAt, initialScan = initialScan) { command ->
        checkpoint()
        shell(command).takeIf { it.exitCode == 0 }?.output?.also { output ->
            if ("telephony.registry" in command)
                slots = output.lineSequence().map { it.trim() }.filter { it.startsWith("slot ") }.toSet()
        }
    }.filterKeys { "slot ${it.slot}" in slots }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    // Older builds and OEMs can omit or restrict the registry. Never infer a refusal.
    emptyMap()
}

// Only the timestamp survives a failed read. Never copy a previous cause or retry.
internal fun unavailableHistory(id: Identity, owner: Identity?, previous: LineState?): NetworkFindings =
    NetworkFindings(historyUnavailable = true, historyAt = previous
        ?.takeIf { id == owner && it.slot == id.slot }?.findings?.historyAt)

internal fun Kadb.failureHints(id: Identity, snapshot: Snapshot?, startedAt: Long, checkpoint: () -> Unit): NetworkFindings? =
    if (snapshot != null && (snapshot.volte == true || snapshot.vowifi == true))
        scanFindings(listOf(id), startedAt, initialScan = false, checkpoint = checkpoint)[id]
    else NetworkFindings()
