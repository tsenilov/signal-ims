package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.telecom.TelecomManager
import android.telephony.CarrierConfigManager
import android.os.Build
import android.os.PersistableBundle
import android.telephony.SubscriptionManager
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.sync.Mutex

internal val radioLock = Mutex()
internal const val LOOPBACK = "127.0.0.1"

internal fun Context.hasPhonePermission() =
    checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

internal fun Context.activeLines(): List<Identity> = try {
    if (!hasPhonePermission()) throw ControlError(NoticeKind.NO_PERMISSION)
    val subs = getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList
        ?: throw ControlError(localized(R.string.device_cannot_list_sims_check_phone_permission, "Не удалось получить список SIM. Проверьте разрешение «Телефон»."))
    subs.filter { it.simSlotIndex >= 0 && SubscriptionManager.isValidSubscriptionId(it.subscriptionId) }
        .map { Identity(it.subscriptionId, it.simSlotIndex, it.carrierId, it.isEmbedded) }
} catch (_: SecurityException) {
    throw ControlError(NoticeKind.NO_PERMISSION)
}

// Display, preflight and boot all use the same per-subscription API. Missing flags stay unknown.
@Suppress("DEPRECATION")
internal fun Context.appliedConfig(subId: Int, vararg keys: String): PersistableBundle? {
    if (!hasPhonePermission() || !SubscriptionManager.isValidSubscriptionId(subId)) return null
    return try {
        val service = getSystemService(CarrierConfigManager::class.java) ?: return null
        val config = if (Build.VERSION.SDK_INT >= 34) service.getConfigForSubId(subId, *keys)
            else service.getConfigForSubId(subId)
        config?.takeIf { CarrierConfigManager.isConfigForIdentifiedCarrier(it) }
    } catch (_: SecurityException) { null }
      catch (_: RuntimeException) { null }
}

internal enum class DiagnosticIssue { OFFLINE, BUSY, ACCESS, NO_RESPONSE, SWITCHES, PROFILE }

internal class MissingSnapshot(message: String) : ControlError(message)

internal fun diagnosticReadIssue(error: Exception, verified: Boolean): DiagnosticIssue {
    val missing = generateSequence<Throwable>(error) { it.cause }.take(12).any {
        it is MissingSnapshot || it is java.net.SocketTimeoutException || it is java.io.EOFException ||
            it is java.util.concurrent.TimeoutException || (verified && it is java.io.IOException)
    }
    return if (missing) DiagnosticIssue.NO_RESPONSE else DiagnosticIssue.ACCESS
}

internal data class Diagnosis(val allowed: Int?, val volte: Boolean?, val vowifi: Boolean?,
                              val voice: Snapshot?, val restore: Boolean, val paused: Boolean,
                              val at: Long = System.currentTimeMillis(), val order: Long = 0L,
                              val issue: DiagnosticIssue? = null,
                              val network: NetworkFindings = NetworkFindings(),
                              val nrMode: NrMode? = null,
                              val modes: CallingModes = CallingModes(),
                              val services: ImsServices = ImsServices(),
                              val offlineEventOrder: Long = 0L,
                              val offlineIdentity: Identity? = null,
                              val serviceSample: ServiceSample? = null,
                              val previousOnly: Boolean = false,
                              // Voice events never change the timestamp of the last settings read.
                              val settingsAt: Long = at)

internal data class CallingModes(val home: Int? = null, val roaming: Int? = null) {
    companion object {
        fun parse(output: String): CallingModes {
            val row = output.lineSequence().map { it.trim() }.filter { it.startsWith("WFC1 ") }
                .singleOrNull() ?: return CallingModes()
            if (!Regex("WFC1 [012?]{2}").matches(row)) return CallingModes()
            return CallingModes(row[5].digitToIntOrNull(), row[6].digitToIntOrNull())
        }
    }
}

// The editor can use an individual availability flag. Diagnostics must never
// turn an unknown flag into an explicit denial. Read both in one Binder call.
internal data class VoicePolicy(val available: Int, val complete: Boolean, val extension: String? = null,
                                val nrMode: NrMode = NrMode.Unknown) {
    val confirmed get() = available.takeIf { complete }
}

internal fun Context.availableVoice(subId: Int) = voicePolicy(subId).available

internal fun Context.voicePolicy(subId: Int, includeExtension: Boolean = false): VoicePolicy =
    readVoicePolicy(includeExtension) { keys -> appliedConfig(subId, *keys) }

// Keep the 5G profile and voice flags from the same subscription and Binder read.
internal fun readVoicePolicy(includeExtension: Boolean, read: (Array<String>) -> PersistableBundle?): VoicePolicy {
    val lte = CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL
    val wifi = CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL
    val keys = if (includeExtension) arrayOf(lte, wifi, LTE_HIDE, *extensionKeys.toTypedArray()) else arrayOf(lte, wifi, NR_MODES)
    val profile = read(keys) ?: return VoicePolicy(0, false)
    val extra = if (includeExtension) runCatching { snapshotFingerprint(profile::carrierValue) }.getOrNull() else null
    return VoicePolicy(Settings(profile.getBoolean(lte), profile.getBoolean(wifi)).bits,
        profile.containsKey(lte) && profile.containsKey(wifi), extra, nrMode(profile.getIntArray(NR_MODES)))
}

internal fun Context.idle(): Boolean = try {
    if (!hasPhonePermission()) throw ControlError(NoticeKind.NO_PERMISSION)
    getSystemService(TelecomManager::class.java)?.isInCall == false
} catch (_: SecurityException) {
    throw ControlError(NoticeKind.NO_PERMISSION)
}

internal class Device(private val context: Context, private val adb: Kadb, private val id: Identity) : Radio {
    private fun command(update: String): String {
        val apk = context.applicationInfo.sourceDir
        require(apk.startsWith("/") && !apk.contains('\'') && !apk.contains('\n'))
        val result = adb.shell("CLASSPATH='$apk' app_process /system/bin win.tshm.signalims.control.PhoneTool " +
            "${id.subId} ${id.slot}$update")
        if (result.exitCode != 0) throw MissingSnapshot(localized(R.string.device_android_could_not_query_ims_refresh, "Android не выполнил запрос IMS. Обновите состояние."))
        return result.output
    }

    private fun query(update: String = "") = Snapshot.parse(command(update))

    fun restartIms() {
        if (id.readbackLine(context.activeLines(), true) != ReadbackLine.CURRENT || !context.idle())
            throw ControlError(localized(R.string.device_ims_restart_cancelled_check_your_sim, "Перезапуск IMS отменён. Проверьте SIM и завершите звонок."))
        val reply = command(" 1").lineSequence().map { it.trim() }.filter { it.startsWith("IMS_RESET ") }
        if (reply.singleOrNull() != "IMS_RESET OK")
            throw ControlError(localized(R.string.device_ims_restart_unconfirmed_check_registration_after, "Android не подтвердил перезапуск IMS. Проверьте регистрацию после перезагрузки телефона."))
    }

    fun snapshot() = query()

    // Foreground read only. Keep the boot reader and mutation protocol unchanged.
    fun details(order: Long): Triple<Snapshot, CallingModes, ServiceSample?> {
        val output = command(" 2")
        return parseDetails(output, id, order)
    }

    override fun read() = snapshot().settings ?: throw ControlError(localized(R.string.device_could_not_read_both_settings, "Не удалось прочитать обе настройки."))

    override fun write(expected: Settings, next: Settings) {
        if (id.readbackLine(context.activeLines(), true) != ReadbackLine.CURRENT) throw ControlError(localized(R.string.device_sim_changed_changes_cancelled, "SIM изменилась. Запись отменена."))
        if (!context.idle()) throw ControlError(localized(R.string.device_end_the_call_first, "Сначала завершите звонок."))
        val observed = query(" ${expected.bits} ${next.bits}").settings
        if (observed == expected) throw SettingIgnored(if (expected.volte != next.volte) "VoLTE" else "VoWiFi")
        if (observed != next) {
            throw ControlError(localized(R.string.device_setting_unconfirmed_check_calling_options_in, "Android не подтвердил настройку. Проверьте доступность звонков в настройках SIM."))
        }
    }
}

internal fun parseDetails(output: String, id: Identity, order: Long): Triple<Snapshot, CallingModes, ServiceSample?> {
    val voice = Snapshot.parse(output)
    return Triple(voice, CallingModes.parse(output), serviceSample(output, id, order, voice))
}

internal fun <T> withDevice(context: Context, port: Int, body: (Kadb) -> T): T =
    withDevice(context, port, {}, body)

internal fun <T> withDevice(context: Context, port: Int, checkpoint: () -> Unit, body: (Kadb) -> T): T {
    require(port in 1..65535)
    PairingIdentity.prepare(context)
    checkpoint()
    return Kadb.create(LOOPBACK, port, 4500, 15000).use { client ->
        checkpoint()
        val check = client.shell("id -u")
        if (check.exitCode != 0 || check.output.trim() != "2000") {
            throw ControlError(localized(R.string.device_wireless_debugging_access_unconfirmed, "Беспроводная отладка не подтвердила доступ."))
        }
        checkpoint()
        body(client)
    }
}
