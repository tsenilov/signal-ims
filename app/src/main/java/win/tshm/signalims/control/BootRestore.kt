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
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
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
        copy(live = live?.let { Snapshot(it.volte, it.vowifi, null) })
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

    // Commit the attempt and its provisional outcome together. Death during IPC
    // must neither expose a previous boot's success nor permit another write.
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
    fun lastFor(id: Identity): BootResult? {
        val raw = prefs.getString("history_" + id.fileName, null) ?: return null
        val at = raw.substringBefore('|').toLongOrNull()?.takeIf { it > 0 } ?: return null
        return BootResult(at, Notice.decode(raw.substringAfter('|')) ?: return null)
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

    fun finish(generation: Int, messages: Map<Identity, Notice>, missing: Set<String>,
               status: (Identity) -> ReadbackLine) {
        if (boot() != generation) return
        val outstanding = due(generation)
        val editor = prefs.edit()
        val results = messages.mapNotNull { (id, notice) ->
            val line = bootRead { status(id) } ?: ReadbackLine.WAIT
            val result = notice.finalFor(line) ?: return@mapNotNull null
            editor.remember(id.fileName, result)
            result.copy(slot = id.slot + 1)
        }.toMutableList()
        val absent = missing.intersect(outstanding)
        if (absent.isNotEmpty()) {
            val notice = Notice(NoticeKind.MISSING_SIM)
            absent.forEach { editor.remember(it, notice) }
            results += notice
        }
        if (results.isNotEmpty()) publish(editor, results, emptySet())
    }

    fun report(vararg notices: Notice, affected: Set<String> = due(boot())) {
        val editor = prefs.edit()
        notices.singleOrNull()?.takeIf { it.slot == null }?.let { notice ->
            affected.forEach { editor.remember(it, notice) }
        }
        publish(editor, notices.toList(), affected)
    }

    private fun publish(editor: SharedPreferences.Editor, notices: List<Notice>, affected: Set<String>) {
        // Limit a shared failure to the SIMs that still need work. Include
        // successes that Android supplied on an earlier retry of this boot.
        val current = bootRead { app.activeLines() }.orEmpty().unambiguousLines()
        val scope = current.filter { it.fileName in affected }
        val lines = if (notices.size == 1 && notices.first().slot == null && scope.size == affected.size &&
            scope.isNotEmpty() && members().size > 1) scope.map { notices.first().copy(slot = it.slot + 1) }
            else notices
        val previous = current.filter { enabled(it) && prefs.getInt("system_" + it.fileName, -1) == boot() &&
            lines.none { report -> report.slot == it.slot + 1 } }
        val summary = (lines + previous.map { Notice(NoticeKind.SYSTEM_RESTORED, it.slot + 1) })
            .sortedBy { it.slot ?: Int.MAX_VALUE }
        val text = summary.joinToString("\n") { it.render() }
        // Publish both journals and their summary in one edit. Cancellation
        // during validation must leave every pre-IPC marker intact.
        editor.putString("result", summary.joinToString("\n") { it.encode() }).putInt("resultBoot", boot()).apply()
        // A notification service failure must not replace the saved outcome
        // with a connection error, or schedule another recovery attempt.
        try { notifyResult(text) }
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
        if (generation < 0 || plan.due(generation).isEmpty()) return
        val work = OneTimeWorkRequestBuilder<BootRestore>()
            .setInputData(workDataOf("boot" to generation))
            .setInitialDelay(25, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 45, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("signal-ims-boot-$generation", ExistingWorkPolicy.KEEP, work)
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

// Give all selected SIMs the same startup window. Once it expires, an
// unavailable carrier profile cannot veto another SIM's only write attempt.
internal fun bootBatch(due: Set<String>, active: List<Identity>, finalAttempt: Boolean,
                       loaded: (Identity) -> Boolean): BootBatch? {
    val eligible = active.unambiguousLines().filter { it.fileName in due }
    val missing = due - eligible.map { it.fileName }.toSet()
    if (!finalAttempt && missing.isNotEmpty()) return null
    val (ready, waiting) = eligible.partition { bootRead { loaded(it) } == true }
    if (!finalAttempt && waiting.isNotEmpty()) return null
    return BootBatch(ready, waiting.associateWith { Notice(NoticeKind.LOADING) }, missing)
}

internal typealias BootReader = (Identity) -> Snapshot?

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
            val live = bootRead { read(id) }
            if (!current(id, outcome)) continue
            messages[id] = messages[id].afterRead(outcome.notice(live))
            if (outcome.needsRecheck(live)) retry[id] = outcome
        }
    }
    try {
        withReader(::sample)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Connection failed to open or close. Only unread entries remain.
        sample { null }
    }
    return retry
}

// When no modem is settling, use the connection that is already open for
// the first read. A null result means the first pass must wait for IMS.
internal fun initialReadback(verified: Map<Identity, BootRecovery.Outcome>,
                             messages: MutableMap<Identity, Notice>,
                             status: (Identity, BootRecovery.Outcome) -> ReadbackLine,
                             read: BootReader): Map<Identity, BootRecovery.Outcome>? {
    if (verified.values.any { it.restart }) return null
    return readBootPass(verified, messages, status) { sample -> sample(read) }
}

class BootRestore(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = applicationContext
    private val plan = BootPlan(app)

    private fun batch(due: Set<String>, active: List<Identity>) =
        bootBatch(due, active, finalAttempt = runAttemptCount >= 5) { id ->
            app.appliedConfig(id.subId, CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL) != null
        }

    private fun waitOrReport(reason: Notice): Result {
        if (runAttemptCount < 5) return Result.retry()
        plan.report(reason)
        return Result.failure()
    }

    // A persisted overlay can already have been reloaded by Android. Confirm it without ADB.
    @Suppress("DEPRECATION")
    private fun alreadyRestored(id: Identity): Boolean {
        if (RecoveryStore(app, id).load() != null) return false
        val profile = ProfileFile(app, id).load() ?: return false
        val plan = profile.applied ?: return false
        if (profile.pending || !plan.persistent) return false
        val service = app.getSystemService(CarrierConfigManager::class.java) ?: return false
        val config = service.getConfigForSubId(id.subId) ?: return false
        return CarrierConfigManager.isConfigForIdentifiedCarrier(config) &&
            config.getString(STAMP) == profile.token && plan.values().all { (k, v) -> config.carrierValue(k) == v }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val generation = inputData.getInt("boot", -1)
        if (generation < 0 || generation != plan.boot() || plan.due(generation).isEmpty()) {
            return@withContext Result.success()
        }
        if (app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            plan.report(Notice(NoticeKind.NO_PERMISSION))
            return@withContext Result.failure()
        }
        val attempted = mutableSetOf<String>()
        val verified = linkedMapOf<Identity, BootRecovery.Outcome>()
        val messages = linkedMapOf<Identity, Notice>()
        var missing = emptySet<String>()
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

        fun finish() = plan.finish(generation, messages, missing) { status(it, verified[it]) }

        try {
            val startup = radioLock.withLock {
                val wanted = plan.due(generation)
                if (wanted.isEmpty()) return@withLock Result.success()
                val active = bootRead { app.activeLines() } ?: return@withLock waitOrReport(Notice(NoticeKind.LOADING))
                val restored = plan.confirmSystemProfiles(generation, active, ::alreadyRestored)
                val due = plan.due(generation)
                if (due.isEmpty()) {
                    plan.report(*restored.toTypedArray(), affected = emptySet())
                    return@withLock Result.success()
                }
                // Skip mDNS during the startup window. Recompute the batch after
                // discovery because subscriptions and user choices can change.
                val initial = batch(due, active) ?: return@withLock Result.retry()
                if (initial.ready.isEmpty()) {
                    if (initial.waiting.isEmpty()) return@withLock waitOrReport(Notice(NoticeKind.NO_SIM))
                    messages.putAll(initial.waiting)
                    missing = initial.missing
                    finish()
                    return@withLock Result.failure()
                }
                if (!app.idle()) return@withLock waitOrReport(Notice(NoticeKind.IN_CALL))
                null
            }
            if (startup != null) return@withContext startup
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val wifi = cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            if (!wifi) return@withContext waitOrReport(Notice(NoticeKind.NEED_WIFI))
            val port = withTimeoutOrNull(14000) {
                LocalDiscovery(app).observe().first { it.connect != null }.connect
            } ?: return@withContext waitOrReport(Notice(NoticeKind.NEED_DEBUG))
            val early = radioLock.withLock {
                // An in-flight package replacement can terminate this process.
                // Retry before marking or writing any SIM.
                if (win.tshm.signalims.updates.Updater.pendingInstall(app))
                    return@withLock waitOrReport(Notice(NoticeKind.LOADING))
                val due = plan.due(generation)
                if (due.isEmpty()) return@withLock Result.success()
                if (!app.idle()) return@withLock waitOrReport(Notice(NoticeKind.IN_CALL))
                val active = bootRead { app.activeLines() } ?: return@withLock waitOrReport(Notice(NoticeKind.LOADING))
                val batch = batch(due, active) ?: return@withLock Result.retry()
                if (batch.ready.isEmpty() && batch.waiting.isEmpty())
                    return@withLock waitOrReport(Notice(NoticeKind.NO_SIM))
                missing = batch.missing
                messages.putAll(batch.waiting)
                if (batch.ready.isEmpty()) return@withLock null
                val worker = currentCoroutineContext()
                withBootSession<Kadb>({ body -> withDevice(app, port, body) }) { adb ->
                    for (id in batch.ready) {
                        worker.ensureActive()
                        // Opening ADB or restarting IMS on the previous line can
                        // take seconds. Never use a stale or ambiguous slot.
                        if (status(id, null) != ReadbackLine.CURRENT) {
                            missing = missing + id.fileName
                            continue
                        }
                        attempted.add(id.fileName)
                        // Record the attempt before IPC. A lost response must not trigger another write.
                        plan.mark(id, generation)
                        try {
                            val device = Device(app, adb, id)
                            val recovery = BootRecovery(ProfileDevice(app, adb, id), ProfileFile(app, id),
                                device, RecoveryStore(app, id))
                            val outcome = recovery.restore(plan.enabled(id)) { app.availableVoice(id.subId) }
                            if (outcome.restart) device.restartIms()
                            verified[id] = outcome
                        } catch (e: CancellationException) {
                            throw e
                        } catch (error: ControlError) {
                            messages[id] = error.notice()
                        } catch (_: Exception) {
                            messages[id] = Notice(NoticeKind.UNVERIFIED)
                        }
                    }
                    worker.ensureActive()
                    firstPass = initialReadback(verified, messages, ::status) { id ->
                        worker.ensureActive()
                        Device(app, adb, id).snapshot()
                    }
                }
                null
            }
            if (early != null) return@withContext early
            // Release the radio lock while the modem settles. Recheck that the user
            // has not edited the line or disabled recovery in the meantime.
            if (verified.values.any { it.restart }) delay(30_000)
            // Only the read-back can be repeated. Never re-enter restore or restart IMS.
            var pending = firstPass ?: verified.toMap()
            val nextPass = if (firstPass == null) 0 else 1
            for (pass in nextPass..1) {
                if (pending.isEmpty()) break
                if (pass == 1) delay(5_000)
                pending = radioLock.withLock {
                    if (plan.boot() != generation) return@withContext Result.success()
                    readBootPass(pending, messages, ::status) { consume ->
                        withDevice(app, port) { adb -> consume { id -> Device(app, adb, id).snapshot() } }
                    }
                }
            }
            radioLock.withLock { finish() }
            if (attempted.isNotEmpty()) Result.success() else Result.failure()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (attempted.isNotEmpty()) {
                // mark() already persisted UNVERIFIED. Only replace it when the
                // original line and its recovery records can still be established.
                try {
                    radioLock.withLock {
                        verified.keys.forEach { messages.putIfAbsent(it, Notice(NoticeKind.INTERRUPTED)) }
                        finish()
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { /* Keep the pre-IPC record. Never retry a write. */ }
                Result.failure()
            } else waitOrReport(Notice(NoticeKind.NO_ADB))
        }
    }
}
