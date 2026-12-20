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
        val editor = prefs.edit().putStringSet("members", updated).remove("result")
        if (paused) editor.putBoolean("paused_" + id.fileName, true) else editor.remove("paused_" + id.fileName)
        // A new manual decision takes precedence over delayed work for this boot.
        if (enable) editor.putInt(id.fileName, boot()) else editor.remove(id.fileName)
        if (!editor.commit()) throw ControlError(localized(R.string.boot_could_not_save_your_restore_preference, "Не удалось сохранить выбор автоприменения."))
    }
    fun due(boot: Int) = members().filter { prefs.getInt(it, -1) != boot }.toSet()
    fun mark(id: Identity, boot: Int) {
        check(prefs.edit().putInt(id.fileName, boot).commit())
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
        val text = notices.joinToString("\n") { it.render() }
        prefs.edit().putString("result", notices.joinToString("\n") { it.encode() }).putInt("resultBoot", boot()).apply()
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
            config.getString(STAMP) == profile.token && plan.values().all { (k, v) -> config.get(k)?.toString() == v }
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
        var missing = false
        try {
            val done = radioLock.withLock {
                val wanted = plan.due(generation)
                val lines = app.activeLines().filter { it.fileName in wanted }
                if (wanted.isNotEmpty() && lines.size == wanted.size &&
                    lines.all { runCatching { alreadyRestored(it) }.getOrDefault(false) }) {
                    lines.forEach { plan.mark(it, generation) }
                    plan.report(Notice(NoticeKind.SYSTEM_RESTORED), affected = wanted)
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
                val eligible = app.activeLines().filter { it.fileName in due }
                if (eligible.size != due.size && runAttemptCount < 5) return@withLock Result.retry()
                if (eligible.isEmpty()) return@withLock waitOrReport(Notice(NoticeKind.NO_SIM))
                missing = eligible.size != due.size
                // The subscription list can arrive before CarrierConfig. Retry only
                // this read-only phase, before any SIM is marked or written.
                if (eligible.any { app.appliedConfig(it.subId, CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL) == null })
                    return@withLock waitOrReport(Notice(NoticeKind.LOADING))
                withDevice(app, port) { adb ->
                    eligible.forEach { id ->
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
            if (verified.values.any { it.restart }) delay(20_000)
            fun status(id: Identity, outcome: BootRecovery.Outcome): ReadbackLine {
                val unchanged = plan.enabled(id) && ProfileFile(app, id).load() == outcome.profile &&
                    RecoveryStore(app, id).load() == outcome.switches
                val lines = if (!unchanged) null else try { app.activeLines() }
                    catch (_: ControlError) { null }
                    catch (_: SecurityException) { null }
                return id.readbackLine(lines, unchanged)
            }

            // Only the read-back can be repeated. Never re-enter restore or restart IMS.
            var pending = verified.toMap()
            for (pass in 0..1) {
                if (pending.isEmpty()) break
                if (pass == 1) delay(10_000)
                val retry = linkedMapOf<Identity, BootRecovery.Outcome>()
                radioLock.withLock {
                    if (plan.boot() != generation) return@withContext Result.success()
                    for ((id, outcome) in pending) {
                        fun skipUnavailable(): Boolean {
                            when (status(id, outcome)) {
                                ReadbackLine.CURRENT -> return false
                                ReadbackLine.WAIT -> {
                                    messages[id] = messages[id].afterRead(Notice(NoticeKind.READBACK_MISSING))
                                    if (pass == 0) retry[id] = outcome
                                }
                                ReadbackLine.CHANGED -> messages.remove(id)
                            }
                            return true
                        }
                        if (skipUnavailable()) continue
                        val live = try {
                            withDevice(app, port) { adb -> Device(app, adb, id).snapshot() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { null }
                        if (skipUnavailable()) continue
                        val notice = outcome.notice(live)
                        messages[id] = messages[id].afterRead(notice)
                        if (pass == 0 && outcome.needsRecheck(live)) retry[id] = outcome
                    }
                }
                pending = retry
            }
            radioLock.withLock {
                if (plan.boot() != generation) return@withLock Result.success()
                val results = messages.filterKeys { id ->
                    verified[id]?.let { status(id, it) != ReadbackLine.CHANGED } ?: plan.enabled(id)
                }.map { (id, status) ->
                    plan.rememberResult(id.fileName, status)
                    status.copy(slot = id.slot + 1)
                }.toMutableList()
                if (missing) results += Notice(NoticeKind.MISSING_SIM)
                if (results.isNotEmpty()) plan.report(*results.toTypedArray())
                Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (started) {
                plan.report(Notice(NoticeKind.INTERRUPTED), affected = attempted)
                Result.failure()
            } else waitOrReport(Notice(NoticeKind.NO_ADB))
        }
    }
}
