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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.tshm.signalims.MainActivity
import win.tshm.signalims.R
import java.util.concurrent.TimeUnit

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
    // Commit the attempt and its provisional outcome together. Death during IPC
    // must neither expose a previous boot's success nor permit another write.
    fun mark(id: Identity, boot: Int, notice: Notice = Notice(NoticeKind.UNVERIFIED)) {
        check(prefs.edit().putInt(id.fileName, boot)
            .putInt("system_" + id.fileName, if (notice.kind == NoticeKind.SYSTEM_RESTORED) boot else -1)
            .putString("history_" + id.fileName, "${System.currentTimeMillis()}|${notice.encode()}").commit())
    }

    fun confirmSystemProfiles(generation: Int, active: List<Identity>, restored: (Identity) -> Boolean): List<Notice> {
        val wanted = due(generation)
        return active.distinct().filter { it.fileName in wanted && restored(it) }.map { id ->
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
        if (member in members()) prefs.edit().putString("history_" + member,
            "${System.currentTimeMillis()}|${notice.copy(slot = null).encode()}").apply()
    }

    fun report(vararg notices: Notice, affected: Set<String> = due(boot())) {
        notices.singleOrNull()?.takeIf { it.slot == null }?.let { notice ->
            affected.forEach { rememberResult(it, notice) }
        }
        // Limit a shared failure to the SIMs that still need work. Include
        // successes that Android supplied on an earlier retry of this boot.
        val current = runCatching { app.activeLines() }.getOrDefault(emptyList())
        val scope = current.filter { it.fileName in affected }
        val lines = if (notices.size == 1 && notices.first().slot == null && scope.size == affected.size &&
            scope.isNotEmpty() && members().size > 1) scope.map { notices.first().copy(slot = it.slot + 1) }
            else notices.toList()
        val previous = current.filter { enabled(it) && prefs.getInt("system_" + it.fileName, -1) == boot() &&
            lines.none { report -> report.slot == it.slot + 1 } }
        val summary = (lines + previous.map { Notice(NoticeKind.SYSTEM_RESTORED, it.slot + 1) })
            .sortedBy { it.slot ?: Int.MAX_VALUE }
        val text = summary.joinToString("\n") { it.render() }
        prefs.edit().putString("result", summary.joinToString("\n") { it.encode() }).putInt("resultBoot", boot()).apply()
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
    this in active -> ReadbackLine.CURRENT
    active.any { it.slot == slot || it.subId == subId } -> ReadbackLine.CHANGED
    else -> ReadbackLine.WAIT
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
    val eligible = active.distinct().filter { it.fileName in due }
    val missing = due - eligible.map { it.fileName }.toSet()
    if (!finalAttempt && missing.isNotEmpty()) return null
    val (ready, waiting) = eligible.partition(loaded)
    if (!finalAttempt && waiting.isNotEmpty()) return null
    return BootBatch(ready, waiting.associateWith { Notice(NoticeKind.LOADING) }, missing)
}

internal typealias BootReader = (Identity) -> Snapshot?

// A pass owns at most one connection. The only operation exposed to the pass
// is a snapshot read. A failed read or close cannot discard a successful peer.
internal fun readBootPass(pending: Map<Identity, BootRecovery.Outcome>,
                          messages: MutableMap<Identity, Notice>,
                          status: (Identity, BootRecovery.Outcome) -> ReadbackLine,
                          withReader: ((BootReader) -> Unit) -> Unit): Map<Identity, BootRecovery.Outcome> {
    val retry = linkedMapOf<Identity, BootRecovery.Outcome>()
    fun current(id: Identity, outcome: BootRecovery.Outcome): Boolean {
        when (status(id, outcome)) {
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
        for ((id, outcome) in candidates) {
            val live = try { read(id) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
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

class BootRestore(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = applicationContext
    private val plan = BootPlan(app)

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
        var started = false
        val verified = linkedMapOf<Identity, BootRecovery.Outcome>()
        val messages = linkedMapOf<Identity, Notice>()
        var missing = emptySet<String>()
        fun status(id: Identity, outcome: BootRecovery.Outcome): ReadbackLine {
            val unchanged = try {
                plan.enabled(id) && ProfileFile(app, id).load() == outcome.profile &&
                    RecoveryStore(app, id).load() == outcome.switches
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { return ReadbackLine.WAIT }
            val lines = if (!unchanged) null else try { app.activeLines() }
                catch (_: ControlError) { null }
                catch (_: SecurityException) { null }
            return id.readbackLine(lines, unchanged)
        }

        try {
            val done = radioLock.withLock {
                val wanted = plan.due(generation)
                if (wanted.isEmpty()) return@withLock true
                val restored = plan.confirmSystemProfiles(generation, app.activeLines()) {
                    runCatching { alreadyRestored(it) }.getOrDefault(false)
                }
                if (plan.due(generation).isEmpty()) {
                    plan.report(*restored.toTypedArray(), affected = emptySet())
                    true
                } else false
            }
            if (done) return@withContext Result.success()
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
                val batch = bootBatch(due, app.activeLines(), finalAttempt = runAttemptCount >= 5) { id ->
                    app.appliedConfig(id.subId, CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL) != null
                } ?: return@withLock Result.retry()
                if (batch.ready.isEmpty() && batch.waiting.isEmpty())
                    return@withLock waitOrReport(Notice(NoticeKind.NO_SIM))
                missing = batch.missing
                messages.putAll(batch.waiting)
                if (batch.ready.isNotEmpty()) withDevice(app, port) { adb ->
                    batch.ready.forEach { id ->
                        started = true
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
                }
                null
            }
            if (early != null) return@withContext early
            // Release the radio lock while the modem settles. Recheck that the user
            // has not edited the line or disabled recovery in the meantime.
            if (verified.values.any { it.restart }) delay(30_000)
            // Only the read-back can be repeated. Never re-enter restore or restart IMS.
            var pending = verified.toMap()
            for (pass in 0..1) {
                if (pending.isEmpty()) break
                if (pass == 1) delay(5_000)
                pending = radioLock.withLock {
                    if (plan.boot() != generation) return@withContext Result.success()
                    readBootPass(pending, messages, ::status) { consume ->
                        withDevice(app, port) { adb -> consume { id -> Device(app, adb, id).snapshot() } }
                    }
                }
            }
            radioLock.withLock {
                if (plan.boot() != generation) return@withLock Result.success()
                val outstanding = plan.due(generation)
                val results = messages.filterKeys { id ->
                    verified[id]?.let { status(id, it) != ReadbackLine.CHANGED }
                        ?: if (id.fileName in attempted) plan.enabled(id) else id.fileName in outstanding
                }.map { (id, status) ->
                    plan.rememberResult(id.fileName, status)
                    status.copy(slot = id.slot + 1)
                }.toMutableList()
                val absent = missing.intersect(outstanding)
                if (absent.isNotEmpty()) {
                    val notice = Notice(NoticeKind.MISSING_SIM)
                    absent.forEach { plan.rememberResult(it, notice) }
                    results += notice
                }
                if (results.isNotEmpty()) plan.report(*results.toTypedArray(), affected = emptySet())
                if (started) Result.success() else Result.failure()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (started) {
                // mark() already persisted UNVERIFIED. Only replace it when the
                // original line and its recovery records can still be established.
                try {
                    radioLock.withLock {
                        if (plan.boot() != generation) return@withLock
                        val results = verified.mapNotNull { (id, outcome) ->
                            if (status(id, outcome) != ReadbackLine.CURRENT) return@mapNotNull null
                            val notice = messages[id] ?: Notice(NoticeKind.INTERRUPTED)
                            plan.rememberResult(id.fileName, notice)
                            notice.copy(slot = id.slot + 1)
                        }
                        if (results.isNotEmpty()) plan.report(*results.toTypedArray(), affected = emptySet())
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { /* Keep the pre-IPC record. Never retry a write. */ }
                Result.failure()
            } else waitOrReport(Notice(NoticeKind.NO_ADB))
        }
    }
}
