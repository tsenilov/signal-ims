package win.tshm.signalims.updates

import win.tshm.signalims.localized
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.BroadcastReceiver
import android.net.Uri
import android.provider.Settings
import androidx.core.content.IntentCompat
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import win.tshm.signalims.BuildConfig
import win.tshm.signalims.MainActivity
import win.tshm.signalims.R
import win.tshm.signalims.control.radioLock
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

// Only choose a default. A user selection always wins, including after an update.
internal fun defaultAutoDownload(installer: String?) = installer != "family.pixel"

private const val SESSION_KEY = "win.tshm.signalims.INSTALL_SESSION"
private const val NOTICE = 406
private const val CHANNEL = "app_updates"
// Keep the persisted job IDs and worker class so upgrades replace the existing schedule.
private const val WORK = "home-check"
private const val START = "home-on-open"
private const val BACKGROUND = "home-after-close"
internal val checkHours = listOf(6L, 12L, 24L)
internal fun intervalHours(stored: Long) = stored.takeIf { it in checkHours } ?: 6L
// Both manual and automatic reads move the deadline. Opening the app must
// never push that deadline out by another complete interval.
internal fun UpdateState.nextCheck(now: Long): Long? {
    if (!automatic) return null
    val latest = maxOf(last, attempted)
    if (latest <= 0L || now < latest) return now
    val remaining = TimeUnit.HOURS.toMillis(intervalHours(hours)) - (now - latest)
    return now + remaining.coerceAtLeast(0L)
}

internal fun UpdateState.due(now: Long) = nextCheck(now) == now
private fun Context.options() = getSharedPreferences("updates-v1", Context.MODE_PRIVATE)

internal data class UpdateState(
    val automatic: Boolean = true,
    val hours: Long = 6L,
    val session: Int? = null,
    val recovered: Boolean = false,
    val ready: Release? = null,
    val busy: Boolean = false,
    val progress: Int? = null,
    val message: String? = null,
    val last: Long = 0,
    val attempted: Long = 0,
    val failure: CheckResult? = null,
)

internal object Updater {
    private val lock = Mutex()
    private val data = MutableStateFlow(UpdateState())
    val state = data.asStateFlow()
    private var initialized = false
    private var cleaned = false

    // Registered only while the host is resumed. Installer results are
    // delivered on the main thread. A background worker only checks presence.
    @Volatile private var confirmationHost: ((Intent) -> Boolean)? = null

    private var deferredConfirmation: Intent? = null

    @Synchronized fun attach(host: (Intent) -> Boolean): () -> Unit {
        confirmationHost = host
        deferredConfirmation?.let { action ->
            deferredConfirmation = null
            if (!host(action)) report(localized(R.string.installer_cannot_start_installation_check_permissions_and,
                "Не удалось начать установку. Проверьте разрешение и свободное место."))
        }
        return { if (confirmationHost === host) confirmationHost = null }
    }

    @Synchronized fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        val prefs = app.options()
        val cached = prefs.getString("ready", null)?.let { runCatching { Release.parse(it) }.getOrNull() }
        val release = cached?.takeIf { it.code > BuildConfig.VERSION_CODE && it.file(app).length() == it.size }
        if (prefs.contains("ready") && release == null) {
            cached?.file(app)?.delete()
            prefs.edit().remove("ready").apply()
            app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        }
        val failure = CheckResult.entries.firstOrNull { it.name == prefs.getString("failure", null) }
        // Until PackageInstaller has been queried, a saved id blocks a
        // second install. It is not by itself permission to cancel anything.
        val automatic = if (prefs.contains("auto")) prefs.getBoolean("auto", true) else {
            val installer = try {
                app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            }
            defaultAutoDownload(installer)
        }
        val savedId = prefs.getInt("session", -1).takeIf { it >= 0 }
        data.value = UpdateState(session = savedId, attempted = prefs.getLong("attempted", 0), failure = failure,
            message = failure?.let { explanation(it) }, automatic = automatic,
            hours = intervalHours(prefs.getLong("hours", 6L)),
            ready = release, last = prefs.getLong("githubLast",0))
        initialized = true
    }

    // Migrate old jobs once per process. Avoid rewriting WorkManager state on
    // every return from Android settings or every display rotation.
    private var scheduled: Triple<Boolean, Long, Long>? = null
    @Synchronized fun schedule(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        init(app)
        val wm = WorkManager.getInstance(app)
        // Old releases used a background installation worker. Downloads alone may run unattended.
        val settings = data.value
        val key = Triple(settings.automatic, settings.hours, maxOf(settings.last, settings.attempted))
        if (!force && scheduled == key) return
        if (scheduled == null) {
            wm.cancelUniqueWork(BACKGROUND)
            wm.cancelUniqueWork(START)
        }
        scheduled = key
        val deadline = settings.nextCheck(System.currentTimeMillis())
        if (deadline == null) {
            wm.cancelUniqueWork(WORK)
            return
        }
        val limits = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresStorageNotLow(true).build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<HomeCheck>(settings.hours, TimeUnit.HOURS)
                .setConstraints(limits)
                .setNextScheduleTimeOverride(deadline)
                .build())
    }

    fun preferences(context: Context, auto: Boolean, hours: Long = data.value.hours) {
        val interval = intervalHours(hours)
        context.options().edit().putBoolean("auto", auto).putLong("hours", interval).remove("install").apply()
        data.update { it.copy(automatic = auto, hours = interval) }
        schedule(context)
    }

    fun report(message: String) = data.update { it.copy(message = message) }

    private fun explanation(result: CheckResult): String? = when (result) {
        CheckResult.NO_NETWORK -> localized(R.string.update_no_network, "Проверьте подключение к интернету.")
        CheckResult.STORAGE -> localized(R.string.update_storage_error, "Не удалось сохранить обновление. Проверьте свободное место на телефоне.")
        CheckResult.FAILED -> localized(R.string.installer_update_failed_check_installation_permission_and, "Не удалось обновить приложение. Проверьте разрешение и свободное место.")
        CheckResult.NETWORK -> localized(R.string.installer_github_unavailable, "Нет связи с GitHub Releases. Повторите попытку.")
        CheckResult.WITHDRAWN -> localized(R.string.update_withdrawn, "Релиз изменён или недоступен. Проверьте обновления снова.")
        CheckResult.UNTRUSTED -> localized(R.string.installer_update_verification_failed_installation_stopped, "Проверка обновления не пройдена. Установка остановлена.")
        else -> null
    }

    private fun discard(app: Context) {
        val old = data.value.ready
        data.update { it.copy(ready = null) }
        app.options().edit().remove("ready").apply()
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        old?.file(app)?.delete()
    }

    private fun record(app: Context, result: CheckResult): CheckResult {
        val now = System.currentTimeMillis()
        val failure = result.takeUnless { it == CheckResult.OK }
        val prefs = app.options().edit().putLong("attempted", now).putString("failure", failure?.name)
        if (failure == null) prefs.putLong("githubLast", now)
        prefs.apply()
        data.update {
            it.copy(last = if (failure == null) now else it.last, attempted = now, failure = failure,
                message = explanation(result) ?: it.message)
        }
        return result
    }

    private fun failed(app: Context, error: Exception): CheckResult {
        val result = checkFailure(error)
        if (result == CheckResult.WITHDRAWN || result == CheckResult.UNTRUSTED) discard(app)
        val outcome = record(app, result)
        if (error is SSLException) report(localized(R.string.installer_server_certificate_unverified_download_stopped,
            "Сертификат сервера не подтверждён. Загрузка остановлена."))
        return outcome
    }

    suspend fun check(context: Context, trigger: UpdateTrigger, retry: Boolean = false): CheckResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        if (!lock.tryLock()) return@withContext CheckResult.BUSY
        try {
            reconcileLocked(app)
            val settings = data.value
            if (trigger == UpdateTrigger.PANEL && !settings.checkOnOpen(System.currentTimeMillis())) return@withContext CheckResult.OK
            if (trigger == UpdateTrigger.BACKGROUND && !settings.due(System.currentTimeMillis()) &&
                !(retry && settings.automatic && settings.failure?.retry(0) == true)) {
                // A manual read may have finished while this worker was queued.
                // Keep one periodic job and move only its next invocation.
                if (settings.automatic) schedule(app, force = true)
                return@withContext CheckResult.OK
            }
            if (data.value.session != null) return@withContext CheckResult.BUSY
            val feed = GitHubFeed(app, trigger)
            // A restricted network is expected for automatic checks. Leave
            // the last user-visible result and the time of the last attempt intact.
            if (trigger != UpdateTrigger.MANUAL && feed.availableNetwork() == null)
                return@withContext CheckResult.NO_NETWORK
            data.update { it.copy(busy = true, message = null) }
            val release = feed.latest()
            val old = data.value.ready
            release.validateListing(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, old, installing = false)
            if (old != null && old != release) discard(app)
            if (release.code == BuildConfig.VERSION_CODE) {
                report(localized(R.string.installer_up_to_date, "Установлена последняя версия"))
            } else {
                val cached = release == old && release.file(app).isFile && try {
                    localFile { release.verify(app) }
                    true
                } catch (_: IllegalArgumentException) {
                    false
                }
                if (!cached) {
                    if (release == old) discard(app)
                    val job = currentCoroutineContext()
                    feed.download(release) { progress ->
                        job.ensureActive()
                        if (trigger != UpdateTrigger.MANUAL && !data.value.automatic) throw CancellationException()
                        data.update { it.copy(progress = progress) }
                    }
                    app.options().edit().putString("ready",release.line).apply()
                }
                data.update { it.copy(ready = release, message = localized(R.string.installer_file_and_signature_verified, "Файл и подпись проверены"), progress = null) }
                if (!cached && confirmationHost == null) notifyReady(app)
            }
            record(app, CheckResult.OK)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is NoUpdateNetwork && trigger != UpdateTrigger.MANUAL) CheckResult.NO_NETWORK
            else failed(app, e)
        } finally {
            data.update { it.copy(busy = false, progress = null) }
            lock.unlock()
            if (trigger != UpdateTrigger.BACKGROUND && data.value.automatic) schedule(app)
        }
    }

    fun permission(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)))
        } catch (_: Exception) { report(localized(R.string.update_allow_installs_from_signal_ims_in, "Разрешите установку из signal-ims в настройках Android.")) }
    }

    // Android may still be confirming an update after our process has been recreated.
    // Never start a second installation from the same button while that session exists.
    internal fun pendingInstall(app: Context): Boolean {
        val id = app.options().getInt("session", -1)
        return id >= 0 && activeSession(app, id)
    }

    private fun activeSession(app: Context, id: Int): Boolean {
        val session = app.packageManager.packageInstaller.getSessionInfo(id) ?: return false
        return matchingInstall(id, session.sessionId, session.installerPackageName, session.appPackageName,
            session.isCommitted)
    }

    // Serialize reconciliation with downloads and commits, including the
    // short interval where the new id is durable but not yet committed.
    suspend fun reconcile(context: Context, cancelId: Int? = null) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        lock.withLock {
            // Cache traversal belongs on IO, serialized with downloads and commits.
            if (!cleaned) {
                cleanUpdates(java.io.File(app.cacheDir, "updates"), data.value.ready?.filename)
                cleaned = true
            }
            reconcileLocked(app, cancelId)
        }
    }

    private fun reconcileLocked(app: Context, cancelId: Int? = null) {
        val prefs = app.options()
        val id = prefs.getInt("session", -1)
        if (id < 0 || (cancelId != null &&
            (cancelId != id || data.value.session != id || !data.value.recovered))) return
        try {
            val pending = reconcileSession(id, cancelId,
                active = { activeSession(app, it) },
                abandon = { app.packageManager.packageInstaller.abandonSession(it) })
            synchronized(this) {
                if (prefs.getInt("session", -1) != id) return
                if (pending) {
                    data.update { it.copy(session = id, recovered = true,
                        message = localized(R.string.update_resume_help,
                            "Установка уже передана Android. Проверьте уведомления. Если подтверждение недоступно, отмените установку и повторите попытку.")) }
                } else {
                    // Android no longer has this committed installation.
                    // Keep the verified APK available for a new explicit tap.
                    prefs.edit().remove("session").apply()
                    deferredConfirmation = null
                    app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
                    data.update { it.copy(session = null, recovered = false, message =
                        if (cancelId != null) localized(R.string.installer_installation_cancelled, "Установка отменена.")
                        else null) }
                }
            }
        } catch (_: RuntimeException) {
            // An IPC failure is not proof of completion or cancellation.
            synchronized(this) {
                if (prefs.getInt("session", -1) == id) data.update {
                    it.copy(session = id, recovered = true,
                        message = localized(R.string.update_cannot_confirm, "Не удалось проверить установку. Проверьте ещё раз."))
                }
            }
        }
    }

    // Only UI button handlers call this. A worker cannot install a downloaded release.
    suspend fun install(context: Context, selected: Release) {
        // A scheduled check may have won the race with a visible button.
        // Wait for it and revalidate the exact release the user tapped.
        lock.lock()
        val app = context.applicationContext
        try {
            val current = data.value
            if (current.session != null) return
            if (!mayInstall(selected, current.ready, current.session, current.busy)) {
                report(checkNotNull(explanation(CheckResult.WITHDRAWN)))
                return
            }
            if (withContext(Dispatchers.IO) { pendingInstall(app) }) {
                report(localized(R.string.installer_android_is_already_installing_an_update, "Android уже устанавливает обновление. Проверьте уведомления."))
                return
            }
            if (!app.packageManager.canRequestPackageInstalls()) {
                permission(context)
                return
            }
            data.update { it.copy(busy = true, message = localized(R.string.installer_preparing_update, "Подготовка обновления…")) }
            withContext(Dispatchers.IO) {
                try {
                    ensureActive()
                    selected.verify(app)
                    ensureActive()
                } catch (e: java.io.IOException) {
                    throw IllegalArgumentException(e)
                }
                // Never hold the SIM operation lock while waiting for GitHub.
                try {
                    GitHubFeed(app, UpdateTrigger.MANUAL).latest().validateListing(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
                        selected, installing = true)
                    record(app, CheckResult.OK)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed(app, e)
                    return@withContext
                }
                val waiting = localized(R.string.update_wait_for_the_sim_operation_to, "Дождитесь завершения операции с SIM.")
                val acquired = awaitRadio(radioLock, onWaiting = { report(waiting) }) {
                    if (pendingInstall(app) || data.value.session != null) {
                        report(localized(R.string.installer_android_is_already_installing_an_update, "Android уже устанавливает обновление. Проверьте уведомления."))
                    } else if (data.value.ready != selected) {
                        report(checkNotNull(explanation(CheckResult.WITHDRAWN)))
                    } else {
                        check(app.packageManager.canRequestPackageInstalls())
                        report(localized(R.string.installer_preparing_update, "Подготовка обновления…"))
                        commit(app, selected)
                    }
                }
                if (!acquired) report(localized(R.string.update_sim_busy_retry, "SIM всё ещё занята. Повторите установку позже."))
            }
        } catch (e: CancellationException) {
            if (data.value.session == null)
                report(localized(R.string.installer_installation_cancelled, "Установка отменена."))
            throw e
        } catch (_: IllegalArgumentException) {
            discard(app)
            report(localized(R.string.installer_file_verification_failed_download_the_update, "Файл не прошёл проверку. Загрузите обновление заново."))
        } catch (_: Exception) {
            report(localized(R.string.installer_cannot_start_installation_check_permissions_and, "Не удалось начать установку. Проверьте разрешение и свободное место."))
        } finally {
            data.update { it.copy(busy = false) }
            lock.unlock()
        }
    }

    @Synchronized fun result(app: Context, id: Int, status: Int, action: Intent?) {
        init(app)
        if (id < 0 || app.options().getInt("session", -1) != id) return
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && action != null) {
            data.update { it.copy(session = id, message = localized(R.string.installer_android_needs_your_confirmation, "Android запрашивает подтверждение.")) }
            // Exactly one route. Never launch an Activity and also post a
            // second copy of the same confirmation in the notification shade.
            if (confirmationHost?.invoke(action) != true && !notifyReady(app, action)) {
                // Notifications may be disabled. Consume this once on resume.
                deferredConfirmation = action
            }
            return
        }
        // A missing status or an incomplete pending callback is not a failure.
        // Preserve the installation guard until Android reports a final result
        // or reconciliation confirms the session is gone.
        if (status < PackageInstaller.STATUS_SUCCESS) {
            data.update { it.copy(session = id, recovered = true,
                message = localized(R.string.update_cannot_confirm, "Не удалось проверить установку. Проверьте ещё раз.")) }
            return
        }
        deferredConfirmation = null
        app.options().edit().remove("session").apply()
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        val message = when (status) {
            PackageInstaller.STATUS_SUCCESS -> localized(R.string.installer_update_installed, "Обновление установлено.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> localized(R.string.installer_installation_cancelled, "Установка отменена.")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> localized(R.string.installer_android_blocked_installation, "Android заблокировал установку.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> localized(R.string.installer_not_enough_space_to_update, "Для обновления не хватает места.")
            else -> localized(R.string.installer_android_did_not_finish_installing_check, "Android не завершил установку. Проверьте обновления.")
        }
        data.update { it.copy(session = null, recovered = false, message = message) }
    }

    private suspend fun commit(app: Context, release: Release) {
        val job = currentCoroutineContext()
        job.ensureActive()
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(PACKAGE)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            setSize(release.size)
        }
        val id = installer.createSession(params)
        submitOnce(prepareAndSubmit = { submitting ->
            installer.openSession(id).use { session ->
                session.openWrite("base.apk",0,release.size).use { output ->
                    release.file(app).inputStream().use { release.stream(it,output) { job.ensureActive() } }
                    session.fsync(output)
                }
                val result = PendingIntent.getBroadcast(app,id,Intent(app, InstallResult::class.java).putExtra(SESSION_KEY, id),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                check(app.options().edit().putInt("session", id).commit())
                app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
                job.ensureActive()
                data.update { it.copy(session = id, recovered = false, message = localized(R.string.installer_installing_1, "Установка ${release.version}…", release.version)) }
                job.ensureActive()
                val sender = result.intentSender
                submitting()
                session.commit(sender)
            }
        }, rollbackPreparation = {
            data.update { it.copy(session = null, recovered = false) }
            app.options().edit().remove("session").apply()
            runCatching { installer.abandonSession(id) }
        }, uncertain = {
            // The callback may have already completed. Do not overwrite it.
            synchronized(this) {
                if (app.options().getInt("session", -1) == id) data.update {
                    it.copy(session = id, recovered = true, message = localized(
                        R.string.update_cannot_confirm, "Не удалось проверить установку. Проверьте ещё раз."))
                }
            }
        })
    }

    private fun notifyReady(app: Context, action: Intent? = null): Boolean {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val destination = action ?: Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = if (action == null) PendingIntent.FLAG_UPDATE_CURRENT else
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT
        val open = PendingIntent.getActivity(app, NOTICE, destination, PendingIntent.FLAG_IMMUTABLE or flags)
        nm.createNotificationChannel(NotificationChannel(CHANNEL,localized(R.string.update_updates, "Обновления"),NotificationManager.IMPORTANCE_DEFAULT))
        if (nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        return try {
            nm.notify(NOTICE, Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_signal_monochrome)
                .setOnlyAlertOnce(true)
                .setContentTitle(localized(R.string.installer_signal_ims_update_available, "Доступно обновление signal-ims"))
                .setContentText(if (action == null) localized(R.string.installer_open_the_app_to_install, "Откройте приложение для установки") else localized(R.string.installer_confirm_installation_in_android, "Подтвердите установку в Android"))
                .setContentIntent(open).setAutoCancel(true).setLocalOnly(true).build())
            true
        } catch (_: SecurityException) { false }
    }
}

class HomeCheck(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    override suspend fun doWork(): Result {
        val result = Updater.check(applicationContext, UpdateTrigger.BACKGROUND, retry = runAttemptCount > 0)
        return when {
            result == CheckResult.OK -> Result.success()
            result.retry(runAttemptCount) -> Result.retry()
            else -> Result.failure()
        }
    }
}

class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val id = intent.getIntExtra(SESSION_KEY, -1)
        if (id < 0 || (intent.hasExtra(PackageInstaller.EXTRA_SESSION_ID) &&
                intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id)) return
        val target = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        if (target != null && target != PACKAGE) return
        val action = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION)
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) else null
        Updater.result(context, id, status, action)
    }
}
