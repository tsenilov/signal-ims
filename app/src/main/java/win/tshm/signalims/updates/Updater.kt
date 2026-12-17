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

private const val SESSION_KEY = "win.tshm.signalims.INSTALL_SESSION"
private const val NOTICE = 406
private const val CHANNEL = "app_updates"
// Keep the persisted job IDs and worker class so upgrades replace the existing schedule.
private const val WORK = "home-check"
private const val START = "home-on-open"
private const val BACKGROUND = "home-after-close"
private const val SIX_HOURS = 6L
private fun Context.options() = getSharedPreferences("updates-v1", Context.MODE_PRIVATE)

internal data class UpdateState(
    val automatic: Boolean = true,
    val session: Int? = null,
    val confirmation: Intent? = null,
    val ready: Release? = null,
    val busy: Boolean = false,
    val progress: Int? = null,
    val message: String? = null,
    val last: Long = 0,
)

internal object Updater {
    private val lock = Mutex()
    private val data = MutableStateFlow(UpdateState())
    val state = data.asStateFlow()
    private var initialized = false

    @Synchronized fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        val prefs = app.options()
        val cached = prefs.getString("ready", null)?.let { runCatching { Release.parse(it) }.getOrNull() }
        val release = cached?.takeIf { it.code > BuildConfig.VERSION_CODE && it.file(app).length() == it.size }
        if (cached != null && release == null) {
            cached.file(app).delete()
            prefs.edit().remove("ready").apply()
            app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        }
        data.value = UpdateState(automatic = prefs.getBoolean("auto",true),
            ready = release, last = prefs.getLong("githubLast",0))
        initialized = true
    }

    fun schedule(context: Context) {
        val app = context.applicationContext
        init(app)
        val wm = WorkManager.getInstance(app)
        // Old releases used a background installation worker. Downloads alone may run unattended.
        wm.cancelUniqueWork(BACKGROUND)
        if (!data.value.automatic) {
            wm.cancelUniqueWork(WORK)
            wm.cancelUniqueWork(START)
            return
        }
        val limits = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresStorageNotLow(true).build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<HomeCheck>(SIX_HOURS, TimeUnit.HOURS)
                .setConstraints(limits).setInitialDelay(SIX_HOURS, TimeUnit.HOURS).build())
        if (System.currentTimeMillis() - data.value.last !in 0L..900_000L) {
            wm.enqueueUniqueWork(START, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<HomeCheck>()
                .setConstraints(limits).build())
        }
    }

    fun preferences(context: Context, auto: Boolean) {
        context.options().edit().putBoolean("auto",auto).remove("install").apply()
        data.update { it.copy(automatic = auto) }
        schedule(context)
    }

    fun report(message: String) = data.update { it.copy(message = message) }

    suspend fun check(context: Context, manual: Boolean) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        if (!lock.tryLock()) return@withContext
        try {
            if (data.value.session != null || (!manual && !data.value.automatic)) return@withContext
            data.update { it.copy(busy = true, message = null) }
            val feed = GitHubFeed(app)
            val release = feed.latest()
            val old = data.value.ready
            val now = System.currentTimeMillis()
            require(release.code >= BuildConfig.VERSION_CODE && (old == null ||
                release.code > old.code || release == old))
            if (release.code == BuildConfig.VERSION_CODE) {
                require(release.version == BuildConfig.VERSION_NAME)
                report(localized(R.string.installer_up_to_date, "Установлена последняя версия"))
            } else {
                val cached = release == old && runCatching { release.verify(app) }.isSuccess
                if (!cached) {
                    if (release == old) {
                        data.update { it.copy(ready = null) }
                        app.options().edit().remove("ready").apply()
                    }
                    val job = currentCoroutineContext()
                    feed.download(release) { progress ->
                        job.ensureActive()
                        if (!manual && !data.value.automatic) throw CancellationException()
                        data.update { it.copy(progress = progress) }
                    }
                    app.options().edit().putString("ready",release.line).apply()
                }
                data.update { it.copy(ready = release, message = localized(R.string.installer_file_and_signature_verified, "Файл и подпись проверены"), progress = null) }
                if (!cached) notifyReady(app)
            }
            app.options().edit().putLong("githubLast",now).apply()
            data.update { it.copy(last = now) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SSLException) {
            report(localized(R.string.installer_server_certificate_unverified_download_stopped, "Сертификат сервера не подтверждён. Загрузка остановлена."))
        } catch (_: IllegalArgumentException) {
            report(localized(R.string.installer_update_verification_failed_installation_stopped, "Проверка обновления не пройдена. Установка остановлена."))
        } catch (_: java.io.IOException) {
            if (manual) report(localized(R.string.installer_github_unavailable, "Нет связи с GitHub Releases. Проверьте Wi-Fi и повторите попытку."))
        } catch (_: Exception) {
            report(localized(R.string.installer_update_failed_check_installation_permission_and, "Не удалось обновить приложение. Проверьте доступ к установке и свободное место."))
        } finally {
            data.update { it.copy(busy = false, progress = null) }
            lock.unlock()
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
    private fun pendingInstall(app: Context): Boolean {
        val id = app.options().getInt("session", -1)
        if (id < 0) return false
        val session = app.packageManager.packageInstaller.getSessionInfo(id) ?: return false
        return matchingInstall(id, session.sessionId, session.installerPackageName, session.appPackageName,
            session.isCommitted)
    }

    // Only UI button handlers call this. A worker cannot install a downloaded release.
    suspend fun install(context: Context, selected: Release) {
        if (!lock.tryLock()) return
        val app = context.applicationContext
        try {
            if (!mayInstall(selected, data.value.ready, data.value.session, data.value.busy)) return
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
                selected.verify(app)
                radioLock.withLock {
                    ensureActive()
                    commit(app, selected)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            report(localized(R.string.installer_file_verification_failed_download_the_update, "Файл не прошёл проверку. Загрузите обновление заново."))
        } catch (_: Exception) {
            report(localized(R.string.installer_cannot_start_installation_check_permissions_and, "Не удалось начать установку. Проверьте разрешение и свободное место."))
        } finally {
            data.update { it.copy(busy = false) }
            lock.unlock()
        }
    }

    fun takeConfirmation(expected: Intent): Boolean {
        val current = data.value
        return current.confirmation === expected &&
            data.compareAndSet(current, current.copy(confirmation = null))
    }

    fun result(app: Context, id: Int, status: Int, action: Intent?) {
        init(app)
        if (id < 0 || app.options().getInt("session", -1) != id) return
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && action != null) {
            data.update { it.copy(session = id, confirmation = action, message = localized(R.string.installer_android_needs_your_confirmation, "Android запрашивает подтверждение.")) }
            notifyReady(app, action)
            return
        }
        app.options().edit().remove("session").apply()
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        val message = when (status) {
            PackageInstaller.STATUS_SUCCESS -> localized(R.string.installer_update_installed, "Обновление установлено.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> localized(R.string.installer_installation_cancelled, "Установка отменена.")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> localized(R.string.installer_android_blocked_installation, "Android заблокировал установку.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> localized(R.string.installer_not_enough_space_to_update, "Для обновления не хватает места.")
            else -> localized(R.string.installer_android_did_not_finish_installing_check, "Android не завершил установку. Проверьте обновления.")
        }
        data.update { it.copy(session = null, confirmation = null, message = message) }
    }

    private fun commit(app: Context, release: Release) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(PACKAGE)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            setSize(release.size)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk",0,release.size).use { output ->
                    release.file(app).inputStream().use { release.stream(it,output) }
                    session.fsync(output)
                }
                val result = PendingIntent.getBroadcast(app,id,Intent(app, InstallResult::class.java).putExtra(SESSION_KEY, id),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                check(app.options().edit().putInt("session", id).commit())
                data.update { it.copy(session = id, message = localized(R.string.installer_installing_1, "Установка ${release.version}…", release.version)) }
                session.commit(result.intentSender)
            }
        } catch (e: Exception) {
            data.update { it.copy(session = null, confirmation = null) }
            app.options().edit().remove("session").apply()
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    fun notifyReady(app: Context, action: Intent? = null) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        val destination = action ?: Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(app,NOTICE,destination,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.createNotificationChannel(NotificationChannel(CHANNEL,localized(R.string.update_updates, "Обновления"),NotificationManager.IMPORTANCE_DEFAULT))
        try {
            nm.notify(NOTICE, Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_signal_monochrome)
                .setOnlyAlertOnce(true)
                .setContentTitle(localized(R.string.installer_signal_ims_update_available, "Доступно обновление signal-ims"))
                .setContentText(if (action == null) localized(R.string.installer_open_the_app_to_install, "Откройте приложение для установки") else localized(R.string.installer_confirm_installation_in_android, "Подтвердите установку в Android"))
                .setContentIntent(open).setAutoCancel(true).setLocalOnly(true).build())
        } catch (_: SecurityException) { }
    }
}

class HomeCheck(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    override suspend fun doWork(): Result {
        Updater.check(applicationContext, false)
        return Result.success()
    }
}

class InstallResult : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val id = intent.getIntExtra(SESSION_KEY, -1)
        if (id < 0 || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, id) != id) return
        val action = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION)
            intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) else null
        Updater.result(context, id, status, action)
    }
}
