package win.tshm.signalims.control

import win.tshm.signalims.localized
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.CarrierConfigManager
import android.provider.Settings.Global
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.tshm.signalims.MainActivity
import win.tshm.signalims.R
import java.util.concurrent.TimeUnit

// A transient Binder or journal failure belongs to this line only. Cancellation
// still stops the entire worker, including any queued work for the other SIM.
private inline fun <T> bootRead(block: () -> T): T? = try { block() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

// A missing second sample says nothing about switches verified on the first pass.
internal fun Notice?.afterRead(next: Notice): Notice =
    if (this != null && kind != NoticeKind.READBACK_MISSING && next.kind == NoticeKind.READBACK_MISSING)
        copy(live = live?.let { proven ->
            next.live?.copy(volte = proven.volte, vowifi = proven.vowifi)
                ?: Snapshot(proven.volte, proven.vowifi, null)
        })
    else next

internal data class BootResult(val at: Long, val notice: Notice)

internal class BootPlan(private val app: Context) {
    private val prefs = app.getSharedPreferences("auto_restore_v1", Context.MODE_PRIVATE)
    fun boot() = Global.getInt(app.contentResolver, Global.BOOT_COUNT, -1)
    fun members() = prefs.getStringSet("members", emptySet()).orEmpty().toSet()
    fun enabled(id: Identity) = id.fileName in members()
    fun disableAll() {
        if (!prefs.edit().clear().commit()) throw ControlError(localized(R.string.boot_could_not_disable_automatic_restore, "Не удалось отключить восстановление."))
    }
    fun paused(id: Identity) = prefs.getBoolean("paused_" + id.fileName, false)
    fun pauseEdit(id: Identity) {
        if (enabled(id)) set(id, false, paused = true)
    }
    fun set(id: Identity, enable: Boolean, paused: Boolean = false) {
        val updated = if (enable) members() + id.fileName else members() - id.fileName
        val editor = prefs.edit().putStringSet("members", updated).remove("result").remove("system_" + id.fileName)
        if (paused) editor.putBoolean("paused_" + id.fileName, true) else editor.remove("paused_" + id.fileName)
        // A new manual decision takes precedence over delayed work for this boot.
        if (enable) editor.putInt(id.fileName, boot()) else editor.remove(id.fileName)
        if (!editor.commit()) throw ControlError(localized(R.string.boot_could_not_save_your_restore_preference, "Не удалось сохранить выбор автоприменения."))
    }
    fun due(boot: Int) = members().filter { prefs.getInt(it, -1) != boot }.toSet()
    // set() removes the system marker even when the owner enables the same
    // settings again while the old worker is waiting for IMS.
    fun ownsAttempt(id: Identity, generation: Int): Boolean {
        val key = id.fileName
        return key in members() && prefs.getInt(key, -1) == generation &&
            prefs.getInt("system_" + key, 0) == -1
    }

    // A lost IPC response must never enable another write.
    fun mark(id: Identity, boot: Int, notice: Notice = Notice(NoticeKind.UNVERIFIED)) {
        check(prefs.edit().putInt(id.fileName, boot)
            .putInt("system_" + id.fileName, if (notice.kind == NoticeKind.SYSTEM_RESTORED) boot else -1)
            .putString("history_" + id.fileName, "${System.currentTimeMillis()}|${notice.encode()}").commit())
    }

    fun confirmSystemProfiles(generation: Int, active: List<Identity>, restored: (Identity) -> Boolean): List<Notice> {
        val wanted = due(generation)
        return active.unambiguousLines().filter { it.fileName in wanted && bootRead { restored(it) } == true }.map { id ->
            val notice = Notice(NoticeKind.SYSTEM_RESTORED)
            mark(id, generation, notice)
            notice.copy(slot = id.slot + 1)
        }
    }
    fun lastResult() = prefs.getString("result", null)?.takeIf { prefs.getInt("resultBoot", -1) == boot() }
        ?.lines()?.mapNotNull { Notice.decode(it)?.render() }?.takeIf { it.isNotEmpty() }?.joinToString("\n")
    fun lastFor(id: Identity) = lastForMember(id.fileName)
    fun lastForMember(key: String): BootResult? {
        val raw = prefs.getString("history_" + key, null) ?: return null
        val at = raw.substringBefore('|').toLongOrNull()?.takeIf { it > 0 } ?: return null
        return BootResult(at, Notice.decode(raw.substringAfter('|')) ?: return null)
    }

    // A user enabling restore manually also writes the boot count but clears
    // the system marker. Never attribute old results to that new decision.
    fun markedResults(generation: Int): Map<String, NoticeKind> = buildMap {
        if (boot() != generation) return@buildMap
        for (key in members()) {
            if (prefs.getInt(key, -1) != generation) continue
            val marker = prefs.getInt("system_" + key, Int.MIN_VALUE)
            if (marker == -1 || marker == generation)
                put(key, lastForMember(key)?.notice?.kind ?: NoticeKind.UNVERIFIED)
        }
    }

    fun results(id: Identity) = callbackFlow {
        val key = "history_" + id.fileName
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed == key) trySend(lastFor(id))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(lastFor(id))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun rememberResult(member: String, notice: Notice) {
        prefs.edit().also { it.remember(member, notice) }.apply()
    }

    private fun SharedPreferences.Editor.remember(member: String, notice: Notice) {
        if (member in members()) putString("history_" + member,
            "${System.currentTimeMillis()}|${notice.copy(slot = null).encode()}")
    }

    // A worker can finish its last write while a line marked in a previous
    // attempt is temporarily missing. Use the same publication gate on both
    // normal completion and process restart. A true result requests a retry.
    @JvmOverloads
    fun finish(generation: Int, messages: Map<Identity, Notice>, missing: Set<String>,
               active: List<Identity> = emptyList(), retry: Boolean = false,
               unavailable: Notice? = null, attempt: Int = 0,
               status: (Identity) -> ReadbackLine): Boolean {
        if (boot() != generation || lastResult() != null) return false
        val editor = prefs.edit()
        val current = mutableMapOf<String, Notice>()
        val unconfirmed = mutableSetOf<String>()
        for ((id, notice) in messages) {
            val line = bootRead { status(id) } ?: ReadbackLine.WAIT
            // A due SIM can be replaced after batch() has already listed it.
            // Drop its stale failure, but keep the gap for the final summary.
            if (line != ReadbackLine.CURRENT) unconfirmed += id.fileName
            val result = notice.finalFor(line) ?: continue
            editor.remember(id.fileName, result)
            if (line == ReadbackLine.CURRENT) current[id.fileName] = result.copy(slot = id.slot + 1)
        }
        if (boot() != generation) return false
        // Never replay a marked command. Once due() is empty, doWork()
        // enters retrySummary and only reads the subscription list.
        val outstanding = due(generation)
        val marked = markedResults(generation)
        for (id in active.unambiguousLines()) {
            if (id in messages || id.fileName !in marked) continue
            val notice = lastFor(id)?.notice ?: Notice(NoticeKind.UNVERIFIED)
            current[id.fileName] = notice.copy(slot = id.slot + 1)
        }
        val unresolved = marked.keys - current.keys
        if (retry || (outstanding.isEmpty() && unavailable?.kind != NoticeKind.NO_PERMISSION &&
                retryBoot(attempt, unresolved))) {
            check(editor.commit())
            return true
        }
        val results = current.values.toMutableList()
        val absent = (missing + unconfirmed).intersect(outstanding)
        if (absent.isNotEmpty()) {
            val notice = unavailable ?: Notice(if (members().size == 1) NoticeKind.NO_SIM else NoticeKind.MISSING_SIM)
            absent.forEach { editor.remember(it, notice) }
            results += notice
        }
        // Never label a replacement with an earlier subscription's result.
        if (unresolved.isNotEmpty()) {
            val warning = unavailable?.takeIf { it.kind == NoticeKind.NO_PERMISSION }
                ?: Notice(NoticeKind.MISSING_SIM)
            if (warning !in results) results += warning
        }
        publish(generation, editor, results)
        return false
    }

    fun retrySummary(generation: Int, attempt: Int, activeLines: () -> List<Identity>): Boolean {
        if (boot() != generation || due(generation).isNotEmpty() || lastResult() != null) return false
        var denied = false
        val active = try { activeLines() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                denied = e is ControlError && e.kind == NoticeKind.NO_PERMISSION
                emptyList()
            }
        return finish(generation, emptyMap(), emptySet(), active,
            unavailable = if (denied) Notice(NoticeKind.NO_PERMISSION) else null, attempt = attempt) {
            error("Summary has no readbacks")
        }
    }

    private fun publish(generation: Int, editor: SharedPreferences.Editor, results: List<Notice>) {
        if (results.isEmpty() || boot() != generation) return
        val summary = results.sortedBy { it.slot ?: Int.MAX_VALUE }
        check(editor.putString("result", summary.joinToString("\n") { it.encode() })
            .putInt("resultBoot", generation).commit())
        if (!summary.needsBootNotification()) return
        try { notifyResult(summary.joinToString("\n") { it.render() }) }
        catch (e: CancellationException) { throw e }
        catch (_: RuntimeException) { /* Per-SIM history is still available. */ }
    }

    private fun notifyResult(text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val channel = "ims_boot"
        manager.createNotificationChannel(NotificationChannel(channel, localized(R.string.boot_after_restart, "После перезагрузки"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app, 2, Intent(app, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(202, Notification.Builder(app, channel).setSmallIcon(R.drawable.ic_signal_monochrome)
            .setContentTitle(localized(R.string.boot_signal_ims_after_restart, "signal-ims · После перезагрузки")).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build())
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val plan = BootPlan(context)
        val generation = plan.boot()
        if (generation < 0) return
        val members = plan.due(generation)
        if (members.isEmpty()) return
        bootRead { BootTrace(context).received(generation, members) }
        WorkManager.getInstance(context).enqueueUniqueWork("signal-ims-boot-$generation",
            ExistingWorkPolicy.KEEP, bootRequest(generation))
    }
}

// Request an immediate job once after unlock. Later retries remain ordinary,
// bounded WorkManager jobs, even when expedited quota is exhausted.
internal fun bootRequest(generation: Int) = OneTimeWorkRequestBuilder<BootRestore>()
    .setInputData(workDataOf("boot" to generation))
    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
    .build()

// Only the first worker waits briefly for network and subscription callbacks.
// All sleeps happen outside radioLock and before opening a wireless session.
internal fun readinessDelay(attempt: Int, sample: Int, reason: NoticeKind): Long? {
    if (attempt != 0 || reason !in setOf(NoticeKind.LOADING, NoticeKind.MISSING_SIM, NoticeKind.NEED_WIFI))
        return null
    return when (sample) {
        0 -> 1500L
        1 -> 2500L
        2 -> 4000L
        else -> null
    }
}

internal enum class ReadbackLine { CURRENT, WAIT, CHANGED }

internal fun Identity.readbackLine(active: List<Identity>?, unchanged: Boolean): ReadbackLine = when {
    !unchanged -> ReadbackLine.CHANGED
    active == null -> ReadbackLine.WAIT
    active.any { it != this && (it.slot == slot || it.subId == subId) } -> ReadbackLine.CHANGED
    this in active -> ReadbackLine.CURRENT
    else -> ReadbackLine.WAIT
}

private fun List<Identity>.unambiguousLines() = distinct().filter {
    it.readbackLine(this, true) == ReadbackLine.CURRENT
}

internal fun Notice.finalFor(line: ReadbackLine): Notice? = when (line) {
    ReadbackLine.CHANGED -> null
    ReadbackLine.WAIT -> afterRead(Notice(NoticeKind.READBACK_MISSING))
    ReadbackLine.CURRENT -> this
}

internal data class BootBatch(
    val ready: List<Identity>,
    val waiting: Map<Identity, Notice>,
    val missing: Set<String>,
)

// A slow or absent SIM remains due without blocking its ready peer.
internal fun bootBatch(due: Set<String>, active: List<Identity>,
                       loaded: (Identity) -> Boolean): BootBatch {
    val eligible = active.unambiguousLines().filter { it.fileName in due }
    val missing = due - eligible.map { it.fileName }.toSet()
    val (ready, waiting) = eligible.partition { bootRead { loaded(it) } == true }
    return BootBatch(ready, waiting.associateWith { Notice(NoticeKind.LOADING) }, missing)
}

internal fun BootBatch.failures(reason: NoticeKind) =
    waiting + ready.associateWith { Notice(reason) }

// Starts nominally at 0, 10, 30, 70, 150, 310 and 630 seconds plus processing time.
internal fun retryBoot(attempt: Int, remaining: Set<String>) = remaining.isNotEmpty() && attempt < 6

internal fun BootBatch.reasons(reason: NoticeKind): Map<String, NoticeKind> = buildMap {
    missing.forEach { put(it, NoticeKind.MISSING_SIM) }
    waiting.forEach { (id, notice) -> put(id.fileName, notice.kind) }
    ready.forEach { put(it.fileName, reason) }
}

// A second SIM can finish loading while its peer is being restored. Reuse
// the open session for that SIM only, before waiting for modem readback.
internal fun BootBatch.candidates(refresh: () -> BootBatch?): Sequence<Identity> = sequence {
    yieldAll(ready)
    if (waiting.isEmpty() && missing.isEmpty()) return@sequence
    val late = missing + waiting.keys.map { it.fileName }
    val current = refresh() ?: return@sequence
    for (id in current.ready) if (id.fileName in late) yield(id)
}

internal typealias BootReader = (Identity) -> Snapshot?
internal typealias BootOutcomes = Map<Identity, BootRecovery.Outcome>

// Scope the timing and the single port refresh to the whole batch. A lost
// transport affects only the lines that failed to produce a current sample.
internal class BootChecks(private val trace: BootTrace.Attempt? = null) {
    private val disconnected = mutableSetOf<Identity>()

    fun observed(id: Identity, notice: Notice) {
        if (trace == null || notice.live == null) return
        if (notice.kind == NoticeKind.CURRENT || notice.kind == NoticeKind.RESTORED)
            bootRead { trace.checked(id.fileName) }
        // Each read has its own timestamp, even if a second line keeps
        // the worker alive long after this SIM's last registration check.
        bootRead { trace.observedVoice(id.fileName, notice.live) }
    }

    fun failed(id: Identity, error: Exception) {
        if (error.isTransportFailure()) disconnected += id
    }

    suspend fun verify(port: Int, verified: BootOutcomes, firstPass: BootOutcomes?,
                       rediscover: suspend (Int) -> Int?,
                       now: () -> Long = ::monotonicMs, pause: suspend (Long) -> Unit = { delay(it) },
                       read: suspend (Int, BootOutcomes, Boolean) -> BootOutcomes) {
        var pending = firstPass ?: verified
        var endpoint = port
        var searched = false
        val start = now()
        suspend fun reconnect(early: Boolean) {
            if (disconnected.isEmpty()) return
            if (searched) {
                pending = pending - disconnected
                return
            }
            val lost = pending.filterKeys { it in disconnected }
            disconnected.clear()
            if (lost.isEmpty()) return
            searched = true
            currentCoroutineContext().ensureActive()
            val replacement = bootRead { rediscover(port) } ?: return
            if (replacement == port || replacement !in 1..65535) return
            currentCoroutineContext().ensureActive()
            endpoint = replacement
            pending = (pending - lost.keys) + (read(endpoint, lost, early) - disconnected)
        }

        // A non-restarting batch has already sampled the open session.
        // Charge ADB and discovery time against the next wait, not on top of it.
        if (firstPass != null) reconnect(false)
        val deadlines = if (firstPass == null) listOf(7_000L, 15_000L, 30_000L) else listOf(5_000L)
        for ((index, deadline) in deadlines.withIndex()) {
            if (pending.isEmpty()) break
            val elapsed = now() - start
            if (index > 0 && elapsed >= deadlines.last()) break
            if (deadline > elapsed) pause(deadline - elapsed)
            currentCoroutineContext().ensureActive()
            val early = firstPass == null && index == 0 && now() - start < deadlines[1]
            pending = read(endpoint, pending, early)
            reconnect(early)
        }
    }
}

// Only this session can mark a line for writing. The next worker builds
// a fresh batch from due(), which excludes every uncertain IPC result.
internal class BootWrites(private val plan: BootPlan, private val generation: Int) {
    val attempted = mutableSetOf<String>()
    val verified = linkedMapOf<Identity, BootRecovery.Outcome>()
    val messages = linkedMapOf<Identity, Notice>()
    var disconnected = false
        private set

    fun restore(id: Identity, write: () -> BootRecovery.Outcome) {
        if (disconnected || plan.boot() != generation || id.fileName !in plan.due(generation)) return
        plan.mark(id, generation)
        attempted.add(id.fileName)
        try {
            verified[id] = write()
        } catch (e: CancellationException) {
            throw e
        } catch (error: ControlError) {
            messages[id] = error.notice()
        } catch (error: Exception) {
            messages[id] = Notice(NoticeKind.UNVERIFIED)
            // An established TLS session can also fail without a nested
            // socket exception. Retire it without retrying its command.
            disconnected = error.isTransportFailure() ||
                generateSequence<Throwable>(error) { it.cause }.take(12).any {
                    it is javax.net.ssl.SSLException || it is java.nio.channels.ClosedChannelException
                }
        }
    }
}

// Once all per-line outcomes are known, a transport close failure cannot
// invalidate them. Failures before that point must reach the worker.
internal fun <T> withBootSession(connect: ((T) -> Unit) -> Unit, run: (T) -> Unit) {
    var completed = false
    try {
        connect {
            run(it)
            completed = true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!completed) throw e
    }
}

// A pass owns at most one connection. The only operation exposed to the pass
// is a snapshot read. A failed read or close cannot discard a successful peer.
internal fun readBootPass(pending: Map<Identity, BootRecovery.Outcome>,
                          messages: MutableMap<Identity, Notice>,
                          status: (Identity, BootRecovery.Outcome) -> ReadbackLine,
                          checks: BootChecks? = null, settling: Boolean = false,
                          withReader: ((BootReader) -> Unit) -> Unit): Map<Identity, BootRecovery.Outcome> {
    val retry = linkedMapOf<Identity, BootRecovery.Outcome>()
    fun current(id: Identity, outcome: BootRecovery.Outcome): Boolean {
        when (bootRead { status(id, outcome) } ?: ReadbackLine.WAIT) {
            ReadbackLine.CURRENT -> return true
            ReadbackLine.WAIT -> {
                messages[id] = messages[id].afterRead(Notice(NoticeKind.READBACK_MISSING))
                retry[id] = outcome
            }
            ReadbackLine.CHANGED -> messages.remove(id)
        }
        return false
    }
    // Validate the next SIM only after finishing the previous one. Avoid even
    // opening a connection if all candidates were removed or are still loading.
    val candidates = pending.asSequence().filter { (id, outcome) -> current(id, outcome) }.iterator()
    if (!candidates.hasNext()) return retry
    fun sample(read: BootReader) {
        var first = true
        for ((id, outcome) in candidates) {
            // hasNext() cached the first candidate before opening ADB.
            val beforeOpen = first
            first = false
            if (beforeOpen && !current(id, outcome)) continue
            val live = try { read(id) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { checks?.failed(id, e); null }
            if (!current(id, outcome)) continue
            val notice = outcome.notice(live)
            messages[id] = messages[id].afterRead(notice)
            checks?.observed(id, notice)
            if (outcome.needsRecheck(live, settling)) retry[id] = outcome
        }
    }
    try {
        withReader(::sample)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Connection failed to open or close. Only unread entries remain.
        sample { throw e }
    }
    return retry
}

// When no modem is settling, use the connection that is already open for
// the first read. A null result means the first pass must wait for IMS.
internal fun initialReadback(verified: Map<Identity, BootRecovery.Outcome>,
                             messages: MutableMap<Identity, Notice>,
                             status: (Identity, BootRecovery.Outcome) -> ReadbackLine,
                             checks: BootChecks? = null,
                             read: BootReader): Map<Identity, BootRecovery.Outcome>? {
    if (verified.values.any { it.restart }) return null
    return readBootPass(verified, messages, status, checks) { sample -> sample(read) }
}

class BootRestore(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = applicationContext
    private val plan = BootPlan(app)

    private fun loaded(id: Identity) =
        app.appliedConfig(id.subId, CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL) != null

    private fun batch(due: Set<String>, active: List<Identity>) = bootBatch(due, active, ::loaded)

    // A persisted overlay can already have been reloaded by Android. Confirm it without ADB.
    @Suppress("DEPRECATION")
    private fun alreadyRestored(id: Identity): Boolean {
        if (RecoveryStore(app, id).load() != null) return false
        val profile = ProfileFile(app, id).load() ?: return false
        val plan = profile.applied ?: return false
        if (profile.pending || !plan.persistent) return false
        val service = app.getSystemService(CarrierConfigManager::class.java) ?: return false
        val config = try {
            service.getConfigForSubId(id.subId) ?: return false
        } catch (_: SecurityException) { return false }
        return CarrierConfigManager.isConfigForIdentifiedCarrier(config) &&
            config.getString(STAMP) == profile.token && plan.values().all { (k, v) -> config.carrierValue(k) == v }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val generation = inputData.getInt("boot", -1)
        if (generation < 0 || generation != plan.boot()) {
            return@withContext Result.success()
        }
        val journal = bootRead { BootTrace(app) }
        val enrolled = radioLock.withLock {
            bootRead { journal?.reconcile(generation, plan.markedResults(generation)) }
            plan.due(generation)
        }
        if (enrolled.isEmpty()) {
            val retry = radioLock.withLock {
                plan.retrySummary(generation, runAttemptCount) { app.activeLines() }
            }
            return@withContext if (retry) Result.retry() else Result.success()
        }
        val trace = bootRead { journal?.start(generation, runAttemptCount, enrolled) }
        val checks = BootChecks(trace)
        val writes = BootWrites(plan, generation)
        val attempted = writes.attempted
        val verified = writes.verified
        val messages = writes.messages
        var firstPass: Map<Identity, BootRecovery.Outcome>? = null
        fun status(id: Identity, outcome: BootRecovery.Outcome?): ReadbackLine {
            val eligible = if (id.fileName in attempted) plan.ownsAttempt(id, generation)
                else id.fileName in plan.due(generation)
            if (!eligible) return ReadbackLine.CHANGED
            val line = id.readbackLine(bootRead { app.activeLines() }, true)
            if (line == ReadbackLine.CHANGED || outcome == null) return line
            val unchanged = bootRead {
                ProfileFile(app, id).load() == outcome.profile && RecoveryStore(app, id).load() == outcome.switches
            } ?: return ReadbackLine.WAIT
            return if (unchanged) line else ReadbackLine.CHANGED
        }

        // Called under radioLock, including after a timeout or transport failure.
        // Re-read assignments and system overlays after discovery and modem waits.
        fun complete(reason: NoticeKind = NoticeKind.LOADING): Result {
            if (plan.boot() != generation) return Result.success()
            var denied = reason == NoticeKind.NO_PERMISSION
            val active = try { app.activeLines() }
                catch (e: CancellationException) { throw e }
                catch (e: ControlError) {
                    denied = denied || e.kind == NoticeKind.NO_PERMISSION
                    null
                } catch (_: RuntimeException) { null }
            if (active != null) plan.confirmSystemProfiles(generation, active, ::alreadyRestored)
            val remaining = plan.due(generation)
            denied = denied || !app.hasPhonePermission()
            val retryWork = !denied && retryBoot(runAttemptCount, remaining)
            val outstanding = if (remaining.isEmpty() || active == null) null else batch(remaining, active)
            if (!retryWork && outstanding != null && !denied) messages.putAll(outstanding.failures(reason))
            val unavailable = when {
                denied -> Notice(NoticeKind.NO_PERMISSION)
                active == null -> Notice(NoticeKind.LOADING)
                else -> null
            }
            val retry = plan.finish(generation, messages, if (denied) remaining else outstanding?.missing ?: remaining,
                active.orEmpty().unambiguousLines().filter { it.fileName !in attempted }, retryWork, unavailable, runAttemptCount) {
                status(it, verified[it])
            }
            bootRead {
                if (plan.boot() != generation) return@bootRead
                val pendingReasons = outstanding?.reasons(reason).orEmpty()
                val results = plan.markedResults(generation).filterKeys { it in enrolled }.toMutableMap()
                for (key in remaining) {
                    // The last identity check can supersede the batch failure.
                    val published = if (retry) null else plan.lastForMember(key)?.notice?.kind
                    results[key] = published ?: unavailable?.kind ?: pendingReasons[key] ?: reason
                }
                trace?.finish(retry, results, remaining)
            }
            return when {
                retry -> Result.retry()
                remaining.isEmpty() -> Result.success()
                else -> Result.failure()
            }
        }

        suspend fun report(reason: NoticeKind) = radioLock.withLock { complete(reason) }

        fun wifiAvailable(): Boolean {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
            return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }

        fun ready(): BootBatch? {
            if (plan.boot() != generation || plan.due(generation).isEmpty()) return null
            val active = bootRead { app.activeLines() } ?: return null
            plan.confirmSystemProfiles(generation, active, ::alreadyRestored)
            return batch(plan.due(generation), active)
        }

        var stage = NoticeKind.LOADING
        try {
            var sample = 0
            while (true) {
                val readiness = radioLock.withLock {
                    if (plan.boot() != generation) return@withContext Result.success()
                    val batch = ready()
                    val due = plan.due(generation)
                    if (due.isEmpty()) return@withContext complete()
                    val reason = when {
                        !app.hasPhonePermission() -> NoticeKind.NO_PERMISSION
                        batch == null -> NoticeKind.LOADING
                        batch.ready.isEmpty() -> if (batch.waiting.isEmpty()) NoticeKind.MISSING_SIM else NoticeKind.LOADING
                        !app.idle() -> NoticeKind.IN_CALL
                        !wifiAvailable() -> NoticeKind.NEED_WIFI
                        else -> null
                    }
                    val reasons = batch?.reasons(reason ?: NoticeKind.NEED_DEBUG)
                    for (member in due) {
                        val why = reasons?.get(member) ?: reason ?: NoticeKind.LOADING
                        bootRead {
                            if (why == NoticeKind.NEED_DEBUG) trace?.searching(member)
                            else trace?.waiting(member, why)
                        }
                    }
                    reason
                } ?: break
                val pause = readinessDelay(runAttemptCount, sample++, readiness)
                    ?: return@withContext report(readiness)
                delay(pause)
            }
            stage = NoticeKind.NEED_DEBUG
            val port = withTimeoutOrNull(14000) {
                LocalDiscovery(app).observe(includePairing = false).connectionPort()
            } ?: return@withContext report(if (wifiAvailable()) NoticeKind.NEED_DEBUG else NoticeKind.NEED_WIFI)
            stage = NoticeKind.NO_ADB
            var blocked = NoticeKind.LOADING
            val early = radioLock.withLock {
                if (win.tshm.signalims.updates.Updater.pendingInstall(app)) return@withLock complete(NoticeKind.CHECK_SETTINGS)
                val batch = ready()?.takeIf { it.ready.isNotEmpty() } ?: return@withLock complete()
                if (!app.idle()) return@withLock complete(NoticeKind.IN_CALL)
                if (!wifiAvailable()) return@withLock complete(NoticeKind.NEED_WIFI)
                val worker = currentCoroutineContext()
                withBootSession<Kadb>({ body -> withDevice(app, port, body) }) { adb ->
                    for (id in batch.candidates { worker.ensureActive(); ready() }) {
                        worker.ensureActive()
                        // Opening ADB or restarting IMS on the previous line can
                        // take seconds. Never use a stale or ambiguous slot.
                        if (generation != plan.boot() || status(id, null) != ReadbackLine.CURRENT) continue
                        if (!app.idle()) { blocked = NoticeKind.IN_CALL; break }
                        if (!wifiAvailable()) { blocked = NoticeKind.NEED_WIFI; break }
                        if (!loaded(id)) {
                            bootRead { trace?.waiting(id.fileName, NoticeKind.LOADING) }
                            continue
                        }
                        if (plan.confirmSystemProfiles(generation, listOf(id), ::alreadyRestored).isNotEmpty()) continue
                        writes.restore(id) {
                            val device = Device(app, adb, id)
                            val recovery = BootRecovery(ProfileDevice(app, adb, id), ProfileFile(app, id),
                                device, RecoveryStore(app, id))
                            val outcome = recovery.restore(plan.enabled(id)) { app.availableVoice(id.subId) }
                            if (outcome.changed) bootRead { trace?.written(id.fileName) }
                            if (outcome.restart) {
                                device.restartIms()
                                bootRead { trace?.settling(id.fileName) }
                            }
                            outcome
                        }
                        if (writes.disconnected) {
                            blocked = NoticeKind.NO_ADB
                            break
                        }
                    }
                    worker.ensureActive()
                    if (writes.disconnected) return@withBootSession
                    firstPass = initialReadback(verified, messages, ::status, checks) { id ->
                        worker.ensureActive()
                        Device(app, adb, id).snapshot()
                    }
                }
                null
            }
            if (early != null) return@withContext early
            // Neither discovery nor modem waits hold radioLock. Only a snapshot
            // reader is exposed after the original write session has closed.
            checks.verify(port, verified, firstPass, rediscover = { old ->
                if (plan.boot() != generation || !wifiAvailable()) null
                else withTimeoutOrNull(5_000) {
                    LocalDiscovery(app).observe(includePairing = false).connectionPort(excluding = old)
                }
            }) { endpoint, pending, settling ->
                radioLock.withLock {
                    if (plan.boot() != generation) return@withLock emptyMap()
                    val worker = currentCoroutineContext()
                    readBootPass(pending, messages, ::status, checks, settling) { consume ->
                        withDevice(app, endpoint, { worker.ensureActive() }) { adb ->
                            consume { id ->
                                worker.ensureActive()
                                Device(app, adb, id).snapshot()
                            }
                        }
                    }
                }
            }
            report(blocked)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            verified.keys.forEach { messages.putIfAbsent(it, Notice(NoticeKind.INTERRUPTED)) }
            val reason = when {
                failure is ControlError && failure.kind == NoticeKind.NO_PERMISSION -> NoticeKind.NO_PERMISSION
                bootRead { wifiAvailable() } == false -> NoticeKind.NEED_WIFI
                else -> stage
            }
            try { report(reason) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // A failed journal commit must never re-enable a marked write.
                val pending = plan.due(generation)
                val again = retryBoot(runAttemptCount, pending)
                bootRead {
                    trace?.finish(again, enrolled.associateWith { NoticeKind.INTERRUPTED }, pending)
                }
                if (again) Result.retry() else Result.failure()
            }
        }
    }
}
