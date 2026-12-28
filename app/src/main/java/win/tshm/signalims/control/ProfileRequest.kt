package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// --no-restart keeps the requesting process alive. No profile, token or SIM data on
// the command line. A new process, a timed-out request and a replay all fail closed.
internal class ProfileRequest(val id: Identity, val record: ProfileRecord, val plan: Plan, val remove: Boolean) {
    val nonce = UUID.randomUUID().toString()
    private val issued = AtomicBoolean()
    fun issueOnce() = issued.compareAndSet(false, true)
    init {
        require(record.pending)
        require(if (remove) record.applied == plan else record.next == plan)
    }

    fun accepts(latest: ProfileRecord?, layers: Layers, value: (String) -> String?): Boolean {
        if (latest != record) return false
        if (remove) return layers.matches(record.token, plan) &&
            canRemoveForReplacement(plan, record.next, record.extension, record.base, value)
        return layers.matches(record.token, null) && value(STAMP) == null && fingerprint(value) == record.base &&
            (record.extension == null || record.extension.matchesBaseline(value))
    }

    fun expected() = if (remove) Check(null, record.base) else Check(plan)
}

// Before replacing a working overlay, check each baseline group that is
// still completely visible. A plus-only override hides no NR or video keys.
// Explicit rollback remains possible even after carrier defaults change.
internal fun canRemoveForReplacement(current: Plan, next: Plan?, extension: String?, base: String,
                                     value: (String) -> String?): Boolean {
    if (next == null) return true
    if (!validExtension(extension, current, next)) return false
    val covered = current.values().keys
    if (profileKeys.none { it in covered } && fingerprint(value) != base) return false
    if (extension == null) return true
    if (extensionKeys.none { it in covered } &&
        extensionFingerprint(value) != extension.substringBefore(':')) return false
    if (extension.hasPlusBase() && !current.hasPlus &&
        plusFingerprint(value) != extension.substringAfter(':')) return false
    return true
}

// Claiming permits read-only preflight. Authorize the mutation separately at
// the call site so a disconnected caller can still revoke a slow preflight.
internal class ProfileQueue(private val millis: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var active: ProfileRequest? = null
    private var started = 0L
    private var claimed = false
    private var begun = false

    fun <T> submit(request: ProfileRequest, run: (String) -> T): T {
        synchronized(this) {
            check(active == null && request.issueOnce())
            started = millis()
            claimed = false
            begun = false
            active = request
        }
        return try { run(request.nonce) } finally {
            synchronized(this) { if (active === request) active = null }
        }
    }

    // Leave time for the response inside the 15 second local ADB timeout.
    private fun fresh() = millis() - started in 0L until 10_000L

    @Synchronized fun take(nonce: String?): ProfileRequest? {
        val request = active ?: return null
        if (claimed || nonce != request.nonce || !fresh()) return null
        claimed = true
        return request
    }

    @Synchronized fun begin(request: ProfileRequest): Boolean {
        if (!claimed || begun || active !== request || !fresh()) return false
        begun = true
        return true
    }

    // Keep ownership until the watcher returns. Only an unambiguous result
    // for a mutation authorized in this process may advance the transaction.
    fun write(request: ProfileRequest, send: (String) -> String?) {
        val (output, authorized) = submit(request) { nonce ->
            val reply = try {
                send(nonce)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            synchronized(this) {
                active = null
                reply to begun
            }
        }
        checkInstrumentation(output.orEmpty())
        if (!authorized) throw ControlError(NoticeKind.WRITE_ERROR)
    }
}

internal val profileQueue = ProfileQueue { android.os.SystemClock.elapsedRealtime() }

internal fun checkInstrumentation(output: String) {
    val lines = output.lineSequence().map { it.trim() }.toList()
    val result = lines.singleOrNull { it.startsWith("INSTRUMENTATION_RESULT: signal=") }?.substringAfter('=')
    val code = lines.singleOrNull { it.startsWith("INSTRUMENTATION_CODE:") }
    if (lines.any { it.startsWith("INSTRUMENTATION_FAILED") ||
        it.startsWith("INSTRUMENTATION_ABORTED") || it.contains("shortMsg=") }) throw ControlError(NoticeKind.WRITE_ERROR)
    if (result == "SUBMITTED" && code == "INSTRUMENTATION_CODE: -1") return
    if (code != "INSTRUMENTATION_CODE: 0") throw ControlError(NoticeKind.WRITE_ERROR)
    throw ControlError(when (result) {
        "UNSUPPORTED" -> localized(R.string.request_android_did_not_provide_the_profile, "Android не предоставил метод изменения профиля в Instrumentation.")
        "DENIED" -> localized(R.string.request_android_rejected_the_instrumentation_request_check, "Android отклонил запрос Instrumentation. Проверьте действующий профиль.")
        "STALE" -> ProfileTransaction.STALE
        "EXPIRED" -> localized(R.string.request_change_request_expired_check_sim_status, "Заявка на изменение устарела. Проверьте состояние SIM.")
        else -> throw ControlError(NoticeKind.WRITE_ERROR)
    })
}

// Poll only reads. A transport failure never falls back to another writer.
internal fun awaitProfile(expected: Check, pause: () -> Unit, removal: ProfileRecord? = null,
                          inspect: () -> Check): Check {
    repeat(12) {
        pause()
        try {
            val current = inspect()
            if (current == expected || (removal != null && current.cleared(removal))) return current
        } catch (error: ControlError) {
            if (it == 11) throw error
        }
    }
    throw ControlError(localized(R.string.request_android_did_not_confirm_the_profile, "Android не подтвердил профиль. Обновите статус SIM."))
}
