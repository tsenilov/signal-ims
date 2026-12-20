package win.tshm.signalims

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import win.tshm.signalims.control.ImsController
import win.tshm.signalims.ui.SignalApp
import win.tshm.signalims.updates.Updater
import win.tshm.signalims.ui.developerSettings
import win.tshm.signalims.ui.openSettings

private const val CHANNEL = "wireless_pairing"
private const val NOTIFICATION_ID = 101
private const val REPLY = "win.tshm.signalims.PAIR"
private const val CANCEL = "win.tshm.signalims.CANCEL_PAIRING"
private const val CODE = "pairing_code"

class MainActivity : ComponentActivity() {
    private val controller: ImsController by viewModels()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enableNotification() else applicationContext.notifyUnavailable()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (controller.getCloseable<PairingNotification>(CHANNEL) == null) {
            // A process restart invalidates the previous dynamic receiver.
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        Updater.init(this)
        setContent { SignalApp() }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch(Dispatchers.IO) { Updater.schedule(applicationContext) }
    }

    fun preparePairingNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            enableNotification()
        }
    }

    private fun enableNotification() {
        val prompt = controller.getCloseable<PairingNotification>(CHANNEL)
            ?: PairingNotification(applicationContext, controller).also { controller.addCloseable(CHANNEL, it) }
        if (prompt.start() && !openSettings(developerSettings(), Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))) {
            Toast.makeText(this, localized(R.string.pair_open_developer_options_manually, "Откройте настройки разработчика вручную."), Toast.LENGTH_LONG).show()
        }
    }
}

private fun Context.notifyUnavailable() {
    Toast.makeText(this, localized(R.string.pair_notifications_are_off_enter_the_code, "Уведомления отключены. Введите код в signal-ims на разделённом экране."), Toast.LENGTH_LONG).show()
}

// Keep the receiver alive across rotation and while Android Settings covers the activity.
private class PairingNotification(
    private val app: Context,
    private val controller: ImsController,
) : BroadcastReceiver(), AutoCloseable {
    private val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private var registered = false
    private var reply: PendingIntent? = null
    private var cancel: PendingIntent? = null
    private var submitted = false

    init {
        controller.viewModelScope.launch {
            controller.state.collect { update() }
        }
    }

    private fun update() {
        if (!registered) return
        val state = controller.state.value
        when {
            state.connected && submitted -> {
                close()
                val open = PendingIntent.getActivity(app, 101, Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val done = Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_signal_monochrome)
                    .setContentTitle(localized(R.string.pair_phone_connected, "Телефон подключён"))
                    .setContentText(localized(R.string.pair_open_signal_ims_to_select_sim, "Открыть signal-ims и выбрать функции для SIM"))
                    .setContentIntent(open).setAutoCancel(true).setLocalOnly(true)
                    .setVisibility(Notification.VISIBILITY_SECRET).setTimeoutAfter(120_000L).build()
                try { notifications.notify(NOTIFICATION_ID, done) } catch (_: SecurityException) { }
            }
            !state.searching || state.connected -> close()
            state.busy -> hide()
            reply == null -> show()
        }
    }

    fun start(): Boolean {
        val state = controller.state.value
        if (!state.searching || state.connected || state.busy) return false
        if (!registered) {
            val filter = IntentFilter(REPLY).apply { addAction(CANCEL) }
            ContextCompat.registerReceiver(app, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
        submitted = false
        show()
        return registered
    }

    override fun onReceive(context: Context, intent: Intent) {
        val state = controller.state.value
        if (!registered || reply == null || !state.searching || state.connected || state.busy) return
        when (intent.action) {
            CANCEL -> {
                close()
                controller.stopDiscovery()
            }
            REPLY -> {
                hide()
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()?.filterNot { it.isWhitespace() }?.asciiDigits(6)
                if (code == null || code.length != 6) {
                    show(localized(R.string.pair_enter_all_six_digits_from_the, "Нужны ровно шесть цифр из окна сопряжения."))
                    return
                }
                submitted = true
                controller.pair(code, null)
                // A repeated validation failure may leave StateFlow unchanged.
                update()
            }
        }
    }

    private fun action(name: String, flags: Int): PendingIntent {
        val intent = Intent(name).setPackage(app.packageName).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        return checkNotNull(PendingIntent.getBroadcast(app, 0, intent, flags or PendingIntent.FLAG_CANCEL_CURRENT))
    }

    private fun show(hint: String? = null) {
        val channel = NotificationChannel(CHANNEL, localized(R.string.pair_adb_pairing, "Сопряжение ADB"), NotificationManager.IMPORTANCE_DEFAULT)
        channel.lockscreenVisibility = Notification.VISIBILITY_SECRET
        notifications.createNotificationChannel(channel)
        if ((Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ||
            !notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            close()
            app.notifyUnavailable()
            return
        }

        val input = RemoteInput.Builder(CODE).setLabel(localized(R.string.pair_six_digits, "Шесть цифр")).build()
        val send = action(REPLY, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val stop = action(CANCEL, PendingIntent.FLAG_IMMUTABLE)
        reply = send
        cancel = stop
        val text = hint ?: if (submitted) localized(R.string.pair_connection_failed_check_the_code_and, "Не удалось подключиться. Проверьте код и повторите ввод.")
            else localized(R.string.pair_enable_wireless_debugging_and_select_pairing, "Включите беспроводную отладку → сопряжение по коду. Введите шесть цифр здесь.")
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_signal_monochrome)
            .setContentTitle(localized(R.string.pair_pair_with_this_phone, "Сопряжение с этим телефоном"))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setLocalOnly(true)
            .setAllowSystemGeneratedContextualActions(false)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(5 * 60_000L)
            .setDeleteIntent(stop)
            .addAction(
                Notification.Action.Builder(null, localized(R.string.pair_enter_code, "Ввести код"), send)
                    .addRemoteInput(input)
                    .setAllowGeneratedReplies(false)
                    .setAuthenticationRequired(true)
                    .build()
            )
            .addAction(Notification.Action.Builder(null, localized(R.string.pair_cancel, "Отменить"), stop).setAuthenticationRequired(true).build())
            .build()
        try {
            notifications.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            close()
            app.notifyUnavailable()
        }
    }

    private fun hide() {
        if (reply == null) return
        notifications.cancel(NOTIFICATION_ID)
        reply?.cancel()
        cancel?.cancel()
        reply = null
        cancel = null
    }

    override fun close() {
        if (!registered) return
        registered = false
        app.unregisterReceiver(this)
        hide()
    }
}
