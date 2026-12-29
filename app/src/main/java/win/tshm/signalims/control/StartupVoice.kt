package win.tshm.signalims.control

// The saved tab is a scheduling hint only. The visible selection and the
// complete subscription list must both be verified again after the read.
internal fun Collection<Identity>.startupLine(selected: Identity?, saved: String?): Identity? =
    selected?.takeIf { it in this }
        ?: saved?.let { token -> firstOrNull { it.fileName == token } }
        ?: minByOrNull { it.slot }

// Reuse the combined foreground sample for the final profile check. Edits
// and ordinary refreshes have no priority line and retain observer-first order.
internal inline fun Map<Int, Identity>.readLines(
    priority: Identity?,
    observe: () -> Unit,
    preview: (Identity, LineState) -> Unit,
    read: (Identity) -> LineState,
): Map<Int, LineState> {
    val rows = linkedMapOf<Int, LineState>()
    if (priority != null && this[priority.subId] == priority) {
        val first = read(priority)
        rows[priority.subId] = first
        preview(priority, first)
    }
    observe()
    for ((sub, id) in this) if (sub !in rows) rows[sub] = read(id)
    return rows
}

internal class StartupRead(private val started: Long, private val discovered: Long) {
    fun elapsed(now: Long) = now - started

    fun linesReady(now: Long, count: Int) = "startup allLinesMs=${elapsed(now)} lines=$count"

    fun durations(ready: Long, displayed: Long): String? {
        if (started > discovered || discovered > ready || ready > displayed) return null
        return "startup discoveryMs=${discovered - started} readMs=${ready - discovered} " +
            "displayMs=${displayed - ready} totalMs=${displayed - started}"
    }
}

// This object is never a member of ControlState.lines. No credentials,
// preferences, profile, recovery or service metadata reach the preview.
class StartupVoice internal constructor(
    internal val id: Identity,
    internal val voice: LineState,
    private val timing: StartupRead,
    private val ready: Long,
) {
    internal fun displayed(owner: Identity, order: Long, now: Long): String? =
        if (owner == id && order == voice.voiceOrder) timing.durations(ready, now) else null
}

// A capability callback alone says nothing about registration. Keep only
// an already measured negative while verifying it. A real onRegistering
// transition (including its subsequent capabilities) always invalidates it.
internal fun LineState.keepsNegative(id: Identity, event: LiveIms): Boolean =
    event.identity == id && slot == id.slot && voiceOrder in 1L until event.order &&
        !previousOnly && registered == false && checkedAt != null &&
        event.elapsed - voiceElapsed in 0L..FRESH_MS &&
        !event.registering && event.bearer == null &&
        (event.registered == false || (event.registered == null && event.voice != null))

internal fun LineState.startupVoice(id: Identity, selected: Boolean, latest: LiveIms?,
                                    timing: StartupRead, now: Long): StartupVoice? {
    if (!selected || slot != id.slot || registered == null || checkedAt == null ||
        voiceOrder <= 0L || now - voiceElapsed !in 0L..FRESH_MS ||
        (latest?.identity == id && latest.order > voiceOrder && !keepsNegative(id, latest))) return null
    val voice = LineState(slot, null, null, registered, lteVoice = lteVoice, wifiVoice = wifiVoice,
        nrVoice = nrVoice, checkedAt = checkedAt, voiceOrder = voiceOrder, voiceElapsed = voiceElapsed,
        voiceOnly = true)
    return StartupVoice(id, voice, timing, now)
}

internal fun ControlState.previewFor(id: Identity): LineState? =
    preview?.takeIf { busy && !connected && it.id == id }?.voice

internal const val STABLE_FRAME_MS = 1_500L

internal enum class FrameLoss { HANDOVER, PAUSED, RESOLVING, UNKNOWN, UNTIMED }

// One visible startup. Count transitions into an unresolved frame, not
// recompositions. Report the first stable frame separately from its dwell.
internal class StartupFrames(val id: Identity, private val timing: StartupRead, private val preview: StartupVoice?) {
    private var seen = false
    private var lost = false
    private var resets = 0

    fun frame(order: Long, now: Long, loss: FrameLoss? = null): String? {
        if (order == 0L) {
            if (!seen || lost) return null
            lost = true
            resets++
            return "startup lossMs=${timing.elapsed(now)} resets=$resets reason=${loss ?: FrameLoss.UNKNOWN}"
        }
        lost = false
        if (seen) return null
        seen = true
        return preview?.displayed(id, order, now)
            ?: "startup firstVisibleMs=${timing.elapsed(now)}"
    }

    fun interrupted(start: Long, now: Long, reason: String) =
        "startup interruptedMs=${timing.elapsed(now)} waitedMs=${now - start} reason=$reason"

    fun stable(now: Long) =
        "startup stableMs=${timing.elapsed(now)} dwellMs=$STABLE_FRAME_MS resets=$resets"
}

// Order and timestamps may change without changing the displayed voice title.
internal data class HeaderTitle(val id: Identity, val registered: Boolean?, val route: Int, val loss: FrameLoss?)

internal data class HeaderFrame(val title: HeaderTitle, val line: LineState) {
    val order get() = if (title.loss == null) line.voiceOrder else 0L

    fun current(latest: LiveIms?): Boolean = order > 0L && !line.previousOnly &&
        (latest == null || latest.identity != title.id || latest.order <= order ||
            line.keepsNegative(title.id, latest))
}
