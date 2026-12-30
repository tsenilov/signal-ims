package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun hasSavedPair(paired: Boolean, keyPresent: Boolean) = paired && keyPresent

internal const val NO_WIFI = "offline:wifi"
internal val DEBUG_OFFLINE get() = localized(R.string.access_wireless_debugging_disconnected_call_status_unknown, "Нет соединения с беспроводной отладкой. Статус звонков пока неизвестен.")

internal enum class AccessFailure { CERTIFICATE, SECURE_CHANNEL, CONNECTION, READ }

internal fun accessFailure(error: Throwable): AccessFailure {
    var secure = false
    for (cause in generateSequence(error) { it.cause }.take(12)) {
        if (cause is ReadFailure) return AccessFailure.READ
        val message = cause.message.orEmpty().uppercase()
        if (cause is java.security.cert.CertificateException ||
            cause is javax.net.ssl.SSLPeerUnverifiedException ||
            listOf("CERTIFICATE_VERIFY_FAILED", "BAD_CERTIFICATE", "BAD CERTIFICATE",
                "CERTIFICATE UNKNOWN", "UNKNOWN CA", "CERTIFICATE REQUIRED",
                "CERTIFICATE EXPIRED").any { it in message }) return AccessFailure.CERTIFICATE
        if (cause is javax.net.ssl.SSLException || "TLS" in message || "SSL" in message)
            secure = true
    }
    return if (secure) AccessFailure.SECURE_CHANNEL else AccessFailure.CONNECTION
}

private class ReadFailure(cause: Exception) : Exception(cause)

private fun AccessFailure.description() = when (this) {
    AccessFailure.CERTIFICATE -> localized(R.string.access19_cert, "Сертификат не прошёл проверку. Сопрягите signal-ims заново по коду.")
    AccessFailure.SECURE_CHANNEL -> localized(R.string.access19_secure, "Не удалось установить защищённое соединение. Проверьте беспроводную отладку.")
    AccessFailure.CONNECTION -> localized(R.string.access19_connect, "Не удалось подключиться к порту. Проверьте беспроводную отладку.")
    AccessFailure.READ -> localized(R.string.access19_read, "Подключение установлено, но прочитать настройки SIM не удалось.")
}

internal fun Exception.isTransportFailure(): Boolean =
    this !is ControlError && this !is CancellationException && accessFailure(this) == AccessFailure.CONNECTION &&
        generateSequence<Throwable>(this) { it.cause }.take(12).any {
            it is java.net.SocketException || it is java.net.SocketTimeoutException ||
                it is java.io.EOFException || it is java.nio.channels.ClosedChannelException
        }

// A transport change can only initiate a new read. Never retry a write, a pairing or a reset.
internal suspend fun <T> readSession(
    port: Int, discover: suspend () -> Int?, read: suspend (Int) -> T
): T {
    return try {
        read(port)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ControlError) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        // A storage or installer error cannot be repaired by looking for another port.
        if (!e.isTransportFailure()) throw e
        val updated = discover()?.takeIf { it != port } ?: throw e
        currentCoroutineContext().ensureActive()
        read(updated)
    }
}

internal fun ControlState.canResumeAccess(resumeEnabled: Boolean) =
    knownPair && resumeEnabled && !busy && !searching && watching == null

data class ControlState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val lines: Map<Int, LineState> = emptyMap(),
    val autoCount: Int = 0,
    val pairingPort: Int? = null,
    val connectPort: Int? = null,
    val searching: Boolean = false,
    val knownPair: Boolean = false,
    val watching: Int? = null,
    val diagnostics: Map<Int, String> = emptyMap(),
    val messageSubId: Int? = null,
    val pairAgain: Boolean = false,
    val offerPairing: Boolean = false,
    val readingHistory: Boolean = false,
    internal val preview: StartupVoice? = null,
) {
    fun messageFor(subId: Int) = message.takeIf { messageSubId == null || messageSubId == subId }
}

data class LineState(
    val slot: Int,
    val volte: Boolean?,
    val vowifi: Boolean?,
    val registered: Boolean?,
    val restore: Settings? = null,
    val conflict: Boolean = false,
    val blocked: String? = null,
    val pending: Boolean = false,
    val autoRestore: Boolean = false,
    val profileCode: Int = 0,
    val profilePending: Boolean = false,
    val profileSaved: Boolean = false,
    val profileBase: String? = null,
    val profileError: String? = null,
    val externalProfile: Boolean = false,
    val profileMissing: Boolean = false,
    val nextCode: Int = 0,
    val availableVoice: Int = 0,
    val lteVoice: Boolean? = null,
    val wifiVoice: Boolean? = null,
    val lastFailure: String? = null,
    val initialCalls: Settings? = null,
    val nrVoice: Boolean? = null,
    val checkedAt: Long? = null,
    val voiceOrder: Long = 0,
    val voiceElapsed: Long = 0,
    val autoPaused: Boolean = false,
    val legacyDenied: Boolean = false,
    val offlineLive: Boolean = false,
    val findings: NetworkFindings = NetworkFindings(),
    val confirmedPolicy: Int? = null,
    val voiceOnly: Boolean = false,
    val extensionBase: String? = null,
    val changedExtension: String? = null,
    val shownExtension: String? = null,
    val nrMode: NrMode? = null,
    val homeMode: Int? = null,
    val roamingMode: Int? = null,
    val serviceSample: ServiceSample? = null,
    val previousOnly: Boolean = false,
    // Preserve the full settings sample across later voice-only callbacks.
    val settingsAt: Long? = null,
    val settingsOrder: Long = 0L,
)

// A single modem sample is authoritative for both switch positions and voice.
// Never combine a new Wi-Fi registration with a stale "off" from an earlier read.
internal fun LineState.withReadback(live: Snapshot?, record: Record?, idle: Boolean, allowed: Int,
                                    stamp: VoiceStamp = VoiceStamp()): LineState {
    val settings = live?.settings
    return copy(previousOnly = false, serviceSample = null, findings = NetworkFindings(), confirmedPolicy = null, nrMode = null, volte = live?.volte, vowifi = live?.vowifi, registered = live?.registered,
        lteVoice = live?.lteVoice, wifiVoice = live?.wifiVoice, availableVoice = allowed,
        nrVoice = live?.nrVoice,
        settingsAt = if (settings != null) stamp.at else null,
        settingsOrder = if (settings != null) stamp.order else 0L,
        checkedAt = if (live?.registered != null) stamp.at else checkedAt,
        voiceOrder = if (live?.registered != null) stamp.order else voiceOrder,
        voiceElapsed = if (live?.registered != null) stamp.elapsed else voiceElapsed,
        restore = record?.original,
        conflict = record != null && settings != null && !record.matches(settings) && settings != record.original,
        blocked = when {
            !idle -> localized(R.string.access_settings_are_locked_during_a_call, "Запись недоступна во время звонка.")
            live == null -> localized(R.string.access_ims_access_unconfirmed_for_this_sim, "Система не подтвердила доступ к IMS для этой SIM.")
            else -> null
        },
        pending = record?.pending != null || (record != null && settings == record.original))
}

internal fun LineState.cleanStart() = profileMissing && profileSaved && profileBase != null &&
    !externalProfile && !pending && !conflict && profileError == null && blocked == null &&
    restore == null && initialCalls != null && volte != null && vowifi != null &&
    initialCalls != Settings(volte, vowifi)

// Only measured voice and time can change without invalidating an open confirmation.
internal fun LineState.editBasis() = copy(settingsAt = null, settingsOrder = 0L, previousOnly = false, serviceSample = null, findings = NetworkFindings(), confirmedPolicy = null, checkedAt = null, voiceOrder = 0, voiceElapsed = 0, lteVoice = null, wifiVoice = null,
    nrVoice = null, registered = null, homeMode = null, roamingMode = null)

// Do not accept the voice part of a stale read, even when the profile
// values are useful. A newer framework event will supply the current route.
internal fun LineState.guardVoice(id: Identity, previous: LineState?, latest: LiveIms?): LineState =
    if (latest?.identity == id && latest.order > voiceOrder && !keepsNegative(id, latest))
        copy(serviceSample = null, registered = null, lteVoice = null, wifiVoice = null, nrVoice = null,
            checkedAt = previous?.checkedAt, voiceOrder = previous?.voiceOrder ?: 0L,
            voiceElapsed = previous?.voiceElapsed ?: 0L)
    else this

// The timestamp remains the original reading. Reopening details must not
// extend the freshness window or wake ADB every time a tab is revisited.
internal fun LineState.recentDiagnosis(id: Identity, event: LiveIms?, now: Long, allowed: Int?): Diagnosis? {
    // Let opening diagnostics finish a pending lookup once. A confirmed
    // LTE voice registration already supersedes the failed attempt.
    if (findings.retryLookupPending && !(registered == true && lteVoice == true)) return null
    if (slot != id.slot || registered == null || checkedAt == null || allowed == null ||
        volte == null || vowifi == null || pending || profilePending || blocked != null ||
        voiceOrder <= 0L || now - voiceElapsed !in 0L until CACHE_MS ||
        (event?.identity == id && event.order > voiceOrder)) return null
    return Diagnosis(allowed, volte, vowifi, Snapshot(volte, vowifi, registered, lteVoice, wifiVoice, nrVoice),
        autoRestore, autoPaused, checkedAt, voiceOrder, network = if (registered) findings.historyOnly()
            else findings.forCalls(allowed and Settings(volte, vowifi).bits), nrMode = nrMode,
        modes = CallingModes(homeMode, roamingMode), serviceSample = serviceSample,
        settingsAt = settingsAt ?: checkedAt, previousOnly = previousOnly || now - voiceElapsed > FRESH_MS)
}

// Pure memory lookup for the first frame. No Binder, disk or radio lock on
// the Compose thread. A replacement SIM in the same slot must start clean.
internal fun ControlState.cachedDiagnosis(id: Identity, owner: Identity?, event: LiveIms?, now: Long,
                                          after: Long = 0L): Diagnosis? {
    if (!connected || connectPort == null || busy || searching || watching != null || id != owner) return null
    val row = lines[id.subId] ?: return null
    if (row.voiceOnly || row.voiceOrder <= after) return null
    return row.recentDiagnosis(id, event, now, row.confirmedPolicy)
}

// A newer complete callback is sufficient to open diagnostics. Reuse only
// the settings from the previous check. Do not mix two transports or service
// samples, or propagate old network failure reasons into a new registration.
internal fun Diagnosis.withFrameworkReading(id: Identity, event: LiveIms, reading: OfflineReading,
                                            now: Long): Diagnosis? {
    if (event.identity != id || reading.id != id || event.order <= order || event.order != reading.order ||
        reading.at != event.observedAt || now - event.elapsed !in 0L..FRESH_MS || issue != null ||
        event.registered == null || event.registered != reading.snapshot.registered) return null
    if (event.registered && (event.voice == null || event.bearer == null ||
            event.bearer == Bearer.OTHER || (event.voice && event.bearer != Bearer.CROSS_SIM &&
                reading.snapshot.confirmedVoice == 0))) return null
    // The settings cache can also be used after a newer framework event.
    // Decide from the verified route, since CELL alone may mean NR.
    if (network.retryLookupPending && !(event.registered && reading.snapshot.lteVoice == true)) return null
    return copy(voice = reading.snapshot, at = reading.at, order = reading.order, previousOnly = false,
        network = network.historyOnly(), serviceSample = null, services = ImsServices())
}

// A framework event can beat the end of the ADB read. guardVoice drops
// the obsolete bearer, but the verified switches still have a valid stamp.
internal fun ControlState.settingsForEvent(id: Identity, owner: Identity?, event: LiveIms,
                                           after: Long, now: Long): Diagnosis? {
    if (!connected || connectPort == null || busy || searching || watching != null ||
        owner != id || event.identity != id) return null
    val row = lines[id.subId] ?: return null
    val stamp = row.settingsAt ?: return null
    if (row.voiceOnly || row.slot != id.slot || row.settingsOrder <= after || event.order <= row.settingsOrder ||
        event.order <= row.voiceOrder || now - stamp !in 0L until CACHE_MS ||
        row.blocked != null || row.profilePending || row.pending || row.conflict ||
        row.confirmedPolicy == null || row.volte == null || row.vowifi == null) return null
    return Diagnosis(row.confirmedPolicy, row.volte, row.vowifi, null, row.autoRestore, row.autoPaused,
        stamp, row.settingsOrder, network = row.findings.historyOnly(), nrMode = row.nrMode, modes = CallingModes(row.homeMode, row.roamingMode))
}

// A manual refresh without Wi-Fi can only have the last Android event.
// Never credit an old registration with the timestamp of a button tap.
internal fun VoiceStamp.measuredVoice(reading: OfflineReading?): VoiceStamp =
    if (reading == null) this else copy(at = reading.at, elapsed = reading.elapsed, order = reading.order.takeIf { it > 0L } ?: order)

internal fun LiveIms?.hasVoiceFor(id: Identity, line: LineState) =
    this != null && identity == id && registered == true && voice == true &&
        bearer == Bearer.CELL && (order >= line.voiceOrder ||
            (line.registered == true && (line.lteVoice == true || line.nrVoice == true)))

// Event order also resolves callbacks in the same millisecond. Allow time
// for the foreground session to release the radio before the one recheck.
internal fun LiveIms.canConfirm(line: LineState, now: Long, lastAttempt: Long?) =
    identity.slot == line.slot && order > line.voiceOrder && elapsed >= line.voiceElapsed &&
        now - elapsed in 0L..12_000L && (lastAttempt == null || now - lastAttempt >= 30_000L)

// Access only under radioLock. A cancelled or superseded read consumed no
// usable result. Charge the cooldown only for publication or a read failure.
internal class VoiceFallbacks {
    private val last = mutableMapOf<Identity, Long>()

    suspend fun attempt(event: LiveIms, line: LineState, now: Long, publish: () -> Boolean) {
        if (!event.canConfirm(line, now, last[event.identity])) return
        currentCoroutineContext().ensureActive()
        val published = try {
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A blocking device call can throw an IO error during cancellation.
            currentCoroutineContext().ensureActive()
            last[event.identity] = now
            throw e
        }
        if (published) last[event.identity] = now
    }
}

internal fun shouldReadVoice(current: LineState, requested: LineState, id: Identity,
                             latest: LiveIms?, trigger: LiveIms?, offline: Boolean, validated: Long = 0): Boolean {
    if (offline || current.slot != id.slot || current.voiceOrder != requested.voiceOrder) return false
    return if (trigger != null) trigger == latest && trigger.identity == id && trigger.order > current.voiceOrder
    else !current.wifiConfirmed(id, latest, validated)
}

// Only a real network return can trigger a fallback. The initial read and
// selection changes use framework events. A late coroutine must not wake ADB.
internal suspend fun followHandover(
    now: () -> Long, wait: suspend (Long) -> Unit, returned: Boolean,
    sample: suspend () -> Unit,
) {
    if (!returned) return
    val start = now()
    wait(28_000)
    if (now() - start in 28_000..36_000) sample()
}

internal fun missingCallback(attached: Boolean, event: LiveIms?, id: Identity, after: Long = 0L) =
    !attached || event?.identity != id || event.order <= after || event.registered == null

internal const val DIAGNOSIS_TIMEOUT_MS = 12_000L
private class DiagnosisSuperseded : CancellationException("Diagnosis superseded")

// Blocking shell calls can return after cancellation. Recheck on the IO
// worker before starting another command and immediately before publishing.
internal fun kotlin.coroutines.CoroutineContext.checkDiagnosis(start: Long, now: Long, selected: Boolean) {
    ensureActive()
    if (!selected || now - start !in 0L until DIAGNOSIS_TIMEOUT_MS)
        throw DiagnosisSuperseded()
}

internal fun ControlState.invalidateDiagnosis(id: Identity): ControlState {
    val row = lines[id.subId] ?: return this
    if (row.slot != id.slot || row.confirmedPolicy == null) return this
    return copy(lines = lines + (id.subId to row.copy(confirmedPolicy = null)))
}

class ImsController(private val app: Application) : AndroidViewModel(app) {
    @Volatile internal var wifiPowerOff = false
        set(value) {
            field = value
            if (value) pauseResumeCheck()
        }
    private val boot = BootPlan(app)
    private val failures = app.getSharedPreferences("activation_results", 0)
    private val pairPrefs = app.getSharedPreferences("wireless", 0)
    private val data = MutableStateFlow(offline(boot.lastResult()))
    val state = data.asStateFlow()
    private var automaticRead: Job? = null
    private val startup = InterruptedStartup()
    private val pendingFrames = MutableStateFlow<StartupFrames?>(null)
    internal val frameSession = pendingFrames.asStateFlow()
    private var awaitingFrame: StartupFrames?
        get() = pendingFrames.value
        set(value) { pendingFrames.value = value }
    private var search: Job? = null
    private var poll: Job? = null
    @Volatile private var identities = emptyMap<Int, Identity>()

    init {
        // Only resume a previously successful local pairing. Never request pairing or write on launch.
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        if (data.value.knownPair && cm?.getNetworkCapabilities(cm.activeNetwork)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true && pairPrefs.getBoolean("resume", true) &&
            app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            establish(null, null, automatic = true, started = monotonicMs())
            startup.track(automaticRead)
        }
    }

    private fun offline(message: String?) = ControlState(
        autoCount = boot.members().size,
        pairAgain = pairPrefs.getBoolean("certificateRejected", false),
        message = message ?: AccessFailure.CERTIFICATE.description().takeIf { pairPrefs.getBoolean("certificateRejected", false) },
        knownPair = hasSavedPair(pairPrefs.getBoolean("paired", false),
            java.io.File(app.noBackupFilesDir, "local-pairing-v1").isFile),
    )

    fun disableAllAutoRestore() {
        if (data.value.busy) return
        data.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { radioLock.withLock { boot.disableAll() } }
                data.update { state ->
                    state.copy(autoCount = 0, lines = state.lines.mapValues { it.value.copy(autoRestore = false, autoPaused = false) },
                        message = localized(R.string.access_automatic_restore_is_off_for_all, "Восстановление выключено для всех SIM."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                data.update { it.copy(message = localized(R.string.access_could_not_confirm_that_restore_is, "Не удалось подтвердить отключение восстановления.")) }
            } finally {
                data.update { it.copy(busy = false) }
            }
        }
    }

    fun startDiscovery(includePairing: Boolean = true) {
        if (search?.isActive == true || data.value.connected) return
        data.update { it.copy(searching = true, message = null, pairingPort = null, connectPort = null) }
        search = viewModelScope.launch {
            try {
                withTimeoutOrNull(180_000) {
                    LocalDiscovery(app).observe(includePairing).collect { found ->
                        data.update { it.copy(pairingPort = found.pairing, connectPort = found.connect) }
                    }
                }
                stopSearch(localized(R.string.access_search_finished_reopen_settings, "Поиск завершён. Откройте настройки заново."))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stopSearch(localized(R.string.access_local_port_not_found_check_wi, "Не удалось найти локальный порт. Проверьте Wi-Fi и повторите поиск."))
            }
        }
    }

    private fun stopSearch(message: String? = null) {
        data.update { it.copy(searching = false, pairingPort = null,
            connectPort = if (it.connected) it.connectPort else null, message = message) }
    }

    fun stopDiscovery() {
        search?.cancel()
        search = null
        stopSearch()
    }

    fun disconnect() {
        if (data.value.busy) return
        startup.discard()
        stopObserving()
        pairPrefs.edit().putBoolean("resume", false).apply()
        stopDiscovery()
        poll?.cancel()
        identities = emptyMap()
        data.value = offline(localized(R.string.access_disconnected_to_revoke_access_forget_signal, "Соединение закрыто. Для отзыва сопряжения удалите signal-ims в настройках отладки."))
    }

    fun connect(port: Int? = null) {
        if (port != null && port !in 1..65535) return
        establish(null, null, port)
    }
    fun pair(code: String, pairingPort: Int?) {
        if (!code.matches(Regex("[0-9]{6}")) || (pairingPort != null && pairingPort !in 1..65535)) {
            data.update { it.copy(message = localized(R.string.access_check_the_six_digit_code_and, "Проверьте шестизначный код и порт сопряжения.")) }
            return
        }
        establish(code, pairingPort)
    }

    private var secureFailures = 0

    private fun failedAccess(error: Exception): ControlState {
        val failure = accessFailure(error)
        // Android can close TLS without giving the client the server-side reason.
        // Never diagnose a revoked certificate from EOF or a connection reset.
        secureFailures = if (failure == AccessFailure.SECURE_CHANNEL) secureFailures + 1 else 0
        if (failure == AccessFailure.CERTIFICATE) {
            val prefs = pairPrefs.edit().putBoolean("resume", false)
            prefs.putBoolean("certificateRejected", true)
            prefs.apply()
        }
        return offline(failure.description())
            .let { it.copy(offerPairing = failure != AccessFailure.READ,
                pairAgain = it.pairAgain || secureFailures >= 2) }
    }

    private fun establish(code: String?, pairing: Int?, manual: Int? = null, automatic: Boolean = false,
                          started: Long? = null) {
        if (data.value.busy || data.value.connected) return
        startup.discard()
        if (manual == null) startDiscovery(includePairing = !automatic)
        data.update { it.copy(busy = true, message = if (code != null) localized(R.string.access_pairing, "Сопряжение…") else localized(R.string.access_looking_for_this_phone, "Ищем телефон…")) }
        val task = viewModelScope.launch {
            var paired = false
            try {
                if (code != null) {
                    val port = pairing ?: withTimeoutOrNull(4500) {
                        state.first { it.pairingPort != null || !it.searching }.pairingPort
                    } ?: throw ControlError(localized(R.string.access_open_the_pairing_dialog_and_enter, "Откройте диалог сопряжения и укажите порт рядом с кодом."))
                    withContext(Dispatchers.IO) {
                        radioLock.withLock {
                            PairingIdentity.prepare(app)
                            Kadb.pair(LOOPBACK, port, code, "signal-ims")
                        }
                    }
                    paired = true
                    pairPrefs.edit().putBoolean("paired", true).remove("certificateRejected").apply()
                    data.update { it.copy(knownPair = true) }
                }
                val port = manual ?: withTimeoutOrNull(12000) {
                    state.first { it.connectPort != null || !it.searching }.connectPort
                } ?: throw ControlError(if (paired) localized(R.string.access_code_accepted_tap_connect_when_debugging, "Код принят. Нажмите «Подключиться», когда отладка станет доступна.")
                    else localized(R.string.access_connection_port_not_found_check_wi, "Порт подключения не найден. Проверьте Wi-Fi и беспроводную отладку."))
                search?.cancel()
                search = null
                data.update { it.copy(pairingPort = null, searching = false) }
                val connected = if (code == null && manual == null && data.value.knownPair)
                    readWithDiscovery(port, started?.let { StartupRead(it, monotonicMs()) }) else session(port, null)
                if (!connected) return@launch
                secureFailures = 0
                pairPrefs.edit().putBoolean("paired", true).putBoolean("resume", true).remove("certificateRejected").apply()
            } catch (e: CancellationException) {
                stopDiscovery()
                throw e
            } catch (e: Exception) {
                if (code == null || paired) {
                    stopDiscovery()
                    data.value = if (e is ControlError) offline(e.message) else failedAccess(e)
                } else {
                    val reason = (e as? ControlError)?.message ?: localized(R.string.access_pairing_unconfirmed_get_a_new_code, "Сопряжение не подтверждено. Получите новый код и проверьте порт.")
                    data.update { it.copy(message = reason, connected = false, lines = emptyMap()) }
                }
            } finally {
                if (!data.value.connected) awaitingFrame = null
                data.update { it.copy(busy = false, readingHistory = false, preview = null) }
            }
        }
        if (automatic) automaticRead = task
    }

    internal fun matches(id: Identity) = identities[id.subId] == id

    // Called on the main thread for an actual frame, never for a saved status.
    internal suspend fun voiceDisplayed(frame: HeaderFrame, displayed: () -> HeaderFrame?) {
        val pending = awaitingFrame ?: return
        val id = frame.title.id
        if (wifiPowerOff || !ImsEvents.selected(id)) return
        if (pending.id != id) {
            awaitingFrame = null
            return
        }
        val now = monotonicMs()
        pending.frame(frame.order, now, frame.title.loss)?.let { android.util.Log.d("SignalTiming", it) }
        if (frame.order == 0L) return
        fun interrupted(reason: String) {
            android.util.Log.d("SignalTiming", pending.interrupted(now, monotonicMs(), reason))
        }
        try {
            delay(STABLE_FRAME_MS)
        } catch (e: CancellationException) {
            interrupted("CANCELLED")
            throw e
        }
        val state = data.value
        val current = displayed()
        val latest = ImsEvents.historyEvents.value[id] ?: ImsEvents.latest.value
        when {
            awaitingFrame !== pending || wifiPowerOff || !ImsEvents.selected(id) -> interrupted("SESSION")
            !(if (state.connected) matches(id) else state.previewFor(id) != null ||
                (state.busy && ImsEvents.attached(id))) -> interrupted("SUBSCRIPTION")
            current == null || current.title != frame.title || !current.current(latest) -> interrupted("CHANGED")
            else -> {
                awaitingFrame = null
                android.util.Log.d("SignalTiming", pending.stable(now))
            }
        }
    }

    private fun cacheBoundary() =
        maxOf(ImsEvents.stoppedAt.takeUnless { it == verifiedStop } ?: 0L, handoverBoundary)

    internal fun cachedDiagnosis(id: Identity, display: LineState? = null): Diagnosis? {
        if (wifiPowerOff || !ImsEvents.selected(id)) return null
        val state = data.value
        val event = ImsEvents.latest.value
        val owner = identities[id.subId]
        val boundary = cacheBoundary()
        val now = monotonicMs()
        state.cachedDiagnosis(id, owner, event, now, boundary)?.let { return it }
        if (event == null || display == null || display.slot != id.slot ||
            display.voiceOrder != event.order || display.checkedAt != event.observedAt) return null
        val reading = OfflineReading(id, Snapshot(null, null, display.registered, display.lteVoice,
            display.wifiVoice, display.nrVoice), event.observedAt, display.voiceOrder, event.elapsed)
        return state.settingsForEvent(id, owner, event, boundary, System.currentTimeMillis())
            ?.withFrameworkReading(id, event, reading, now)
    }

    fun refresh() = execute(null)

    @Volatile private var verifiedStop = -1L
    @Volatile private var resumeCheck: Job? = null

    // Called only for a foreground return on the previous Wi-Fi. A real network
    // switch is owned by wifiReturned(). A manual refresh never takes this path.
    internal fun resumeOnWifi(network: android.net.Network, gapMs: Long) {
        val before = data.value
        if (!before.connected || before.busy || before.watching != null || before.searching ||
            wifiPowerOff || !ImsEvents.visible) return
        val known = identities
        data.value = before.copy(busy = true)
        resumeCheck = viewModelScope.launch {
            val fallback: Boolean
            var reason = ResumeReason.CONTINUOUS
            try {
                val verified = withContext(Dispatchers.IO) {
                    try {
                        app.verifyResume(network, gapMs, known, before.lines) { reason = it }
                    } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { reason = ResumeReason.READ_FAILED; null }
                }
                if (!ImsEvents.visible || wifiPowerOff || known != identities ||
                    !withContext(Dispatchers.IO) { runCatching { app.sameWifi(network) }.getOrDefault(false) })
                    return@launch
                fallback = verified == null || data.value.lines != before.lines
                if (data.value.lines != before.lines) reason = ResumeReason.STATE_CHANGED
                if (verified != null && !fallback) {
                    verifiedStop = ImsEvents.stoppedAt
                    data.update { it.copy(lines = verified) }
                }
            } finally {
                data.update { it.copy(busy = false) }
            }
            android.util.Log.d("SignalResume", (if (fallback) "Refresh " else "Reuse ") + reason.name)
            if (fallback) execute(null, automatic = true)
        }
    }

    // The resumed Wi-Fi collector also covers a pause before its first
    // network callback. Wait for discovery and any blocking read to unwind.
    internal suspend fun resumeStartup(network: android.net.Network) {
        startup.resume(eligible = {
            val state = data.value
            ImsEvents.visible && !wifiPowerOff && !state.connected &&
                state.canResumeAccess(pairPrefs.getBoolean("resume", true)) &&
                app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED &&
                runCatching { app.sameWifi(network) }.getOrDefault(false)
        }) { establish(null, null, automatic = true, started = monotonicMs()) }
    }

    internal fun pauseResumeCheck() {
        startup.pause(data.value.connected)
        resumeCheck?.cancel()
        automaticRead?.cancel()
        poll?.cancel()
        awaitingFrame = null
        data.update { if (it.preview == null) it else it.copy(preview = null) }
    }

    // One foreground request on the selected line. Never initiate pairing,
    // modify the profile or replace editor state with a diagnostic result.
    internal suspend fun diagnose(id: Identity, online: Boolean, allowRecent: Boolean = false,
                                  onVoice: (Diagnosis) -> Unit = {}): Diagnosis? = withContext(Dispatchers.IO) {
        val diagnosisStarted = monotonicMs()
        try {
            if (online && allowRecent) {
                resumeCheck?.join()
                data.first { !it.busy }
            }
            radioLock.withLock {
                if (!id.stillActive { app.activeLines() }) return@withLock null
                val state = data.value
                val port = state.connectPort?.takeIf { online && !wifiPowerOff && state.connected &&
                    !state.busy && state.watching == null && identities[id.subId] == id }
                if (allowRecent && port != null) {
                    // A concurrent session may have completed while we waited for the lock.
                    val boundary = cacheBoundary()
                    val event = ImsEvents.latest.value?.takeIf { it.identity == id }
                    val prior = state.cachedDiagnosis(id, identities[id.subId], null, monotonicMs(), boundary)
                        ?: event?.let { state.settingsForEvent(id, identities[id.subId], it, boundary, System.currentTimeMillis()) }
                    if (prior != null) {
                        val recent = if (event == null || event.order <= prior.order) prior
                            else if (ImsEvents.attached(id)) app.voiceReading(id, event)?.let {
                                prior.withFrameworkReading(id, event, it, monotonicMs())
                            } else null
                        val policy = app.voicePolicy(id.subId)
                        if (recent != null && recent.allowed == policy.confirmed &&
                            id.stillActive { app.activeLines() } && ImsEvents.visible &&
                            boundary == cacheBoundary() && state === data.value && !wifiPowerOff &&
                            ImsEvents.latest.value?.takeIf { it.identity == id } == event)
                            return@withLock recent.copy(nrMode = policy.nrMode)
                    }
                }
                // A diagnosis can queue behind a refresh. Do not open a
                // connection if its screen was dismissed in the meantime.
                if (port != null && (!ImsEvents.visible || wifiPowerOff || !matches(id) ||
                        state !== data.value || win.tshm.signalims.updates.Updater.pendingInstall(app)))
                    return@withLock null
                val start = VoiceStamp()
                var hints = NetworkFindings()
                var modes = CallingModes()
                var capabilities: ServiceSample? = null
                val context = currentCoroutineContext()
                val checkpoint = {
                    context.checkDiagnosis(diagnosisStarted, monotonicMs(),
                        port == null || (!wifiPowerOff && ImsEvents.selected(id) && matches(id)))
                }
                checkpoint()
                // Invalidate before the blocking read. A timeout must not make
                // the old success current again when the user returns to this SIM.
                val readState = if (port != null) state.invalidateDiagnosis(id) else state
                if (readState !== state && !data.compareAndSet(state, readState)) return@withLock null
                var readIssue = DiagnosticIssue.ACCESS
                var verified = false
                var measuredElapsed = start.elapsed
                fun voiceReport(live: Snapshot?): Diagnosis? {
                    checkpoint()
                    val event = ImsEvents.latest.value?.takeIf { it.identity == id && ImsEvents.attached(id) }
                    val fallback = when {
                        !online || wifiPowerOff -> app.offlineReading(id, event, state.lines[id.subId])
                        event != null && event.order > (state.lines[id.subId]?.voiceOrder ?: 0L) &&
                            (live == null || event.order > start.order) -> app.voiceReading(id, event)
                        else -> null
                    }
                    val policy = app.voicePolicy(id.subId)
                    val allowed = policy.confirmed
                    if (!id.stillActive { app.activeLines() }) return null
                    val newest = ImsEvents.latest.value?.takeIf { it.identity == id }
                    val voice = when {
                        fallback != null && fallback.order != 0L && newest?.order != fallback.order -> null
                        newest != event && newest != null && newest.order > start.order -> null
                        fallback != null -> fallback.snapshot
                        !online || wifiPowerOff -> null
                        else -> live
                    }
                    val issue = when {
                        !online || wifiPowerOff -> DiagnosticIssue.OFFLINE
                        state.busy || state.watching != null -> DiagnosticIssue.BUSY
                        live == null -> readIssue
                        allowed == null -> DiagnosticIssue.PROFILE
                        live.settings == null -> DiagnosticIssue.SWITCHES
                        else -> null
                    }
                    val measured = start.measuredVoice(fallback?.takeIf { voice != null })
                    measuredElapsed = measured.elapsed
                    return Diagnosis(allowed, live?.volte, live?.vowifi, voice, boot.enabled(id), boot.paused(id),
                        at = measured.at, order = measured.order, issue = issue, nrMode = policy.nrMode,
                        settingsAt = if (issue == DiagnosticIssue.OFFLINE || live?.settings == null) 0L else start.at,
                        offlineEventOrder = if (issue == DiagnosticIssue.OFFLINE && voice != null) fallback?.order ?: 0L else 0L,
                        offlineIdentity = if (issue == DiagnosticIssue.OFFLINE) id else null,
                        serviceSample = capabilities.takeIf { live != null && fallback == null && issue == null },
                        modes = if (live != null && online && !wifiPowerOff) modes else CallingModes())
                }
                var published = readState
                fun publishVoice(report: Diagnosis) {
                    checkpoint()
                    val voice = report.voice
                    val row = readState.lines[id.subId]
                    if (report.issue == null && voice?.registered != null && row?.slot == id.slot &&
                        row.volte == report.volte && row.vowifi == report.vowifi && row.voiceOrder <= report.order && matches(id)) {
                        val updated = row.copy(previousOnly = false, findings = hints, registered = voice.registered,
                            confirmedPolicy = report.allowed, voiceOnly = false, nrMode = report.nrMode ?: row.nrMode,
                            serviceSample = report.serviceSample, homeMode = report.modes.home, roamingMode = report.modes.roaming,
                            lteVoice = voice.lteVoice, wifiVoice = voice.wifiVoice, nrVoice = voice.nrVoice,
                            settingsAt = report.settingsAt, settingsOrder = start.order,
                            voiceOrder = report.order, checkedAt = report.at, voiceElapsed = measuredElapsed)
                        val next = readState.copy(lines = readState.lines + (id.subId to updated))
                        if (data.compareAndSet(readState, next)) published = next
                    }
                }
                val report = try {
                    port?.let { withDevice(app, it, checkpoint) { adb ->
                        verified = true
                        val connectedAt = monotonicMs()
                        val (sample, preferences, services) = Device(app, adb, id).details(start.order)
                        capabilities = services
                        modes = preferences
                        val first = voiceReport(sample) ?: return@withDevice null
                        checkpoint()
                        val voiceAt = monotonicMs()
                        if (first.issue == null && (sample.volte == true || sample.vowifi == true)) {
                            // If the second stage is cancelled, the first stage remains usable.
                            hints = unavailableHistory(id, identities[id.subId], state.lines[id.subId])
                            publishVoice(first)
                            onVoice(first.copy(network = hints))
                            hints = adb.failureHints(id, sample, diagnosisStarted, checkpoint) ?: hints
                            checkpoint()
                            if (!id.stillActive { app.activeLines() } ||
                                (ImsEvents.latest.value?.takeIf { it.identity == id }?.order ?: 0L) > first.order)
                                return@withDevice null
                        }
                        android.util.Log.d("SignalTiming", "diagnosticRead waitAndConnectMs=${connectedAt - diagnosisStarted} " +
                            "voiceMs=${voiceAt - connectedAt} historyMs=${monotonicMs() - voiceAt}")
                        first.copy(network = if (first.voice?.registered == false && first.issue == null)
                            hints.forCalls(requireNotNull(first.allowed) and requireNotNull(sample.settings).bits)
                            else hints.historyOnly())
                    } } ?: if (port == null) voiceReport(null) else null
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                      readIssue = diagnosticReadIssue(e, verified)
                      voiceReport(null)
                  }
                report?.also {
                    checkpoint()
                    if (published === readState) {
                        publishVoice(it)
                    } else if (it.issue == null && matches(id)) {
                        val row = published.lines[id.subId] ?: return@also
                        data.compareAndSet(published, published.copy(lines = published.lines +
                            (id.subId to row.copy(findings = hints))))
                    }
                }
            }
        } catch (_: DiagnosisSuperseded) { null }
          catch (e: CancellationException) { throw e }
          catch (_: Exception) { null }
    }

    @Volatile private var handoverBoundary = 0L
    internal suspend fun wifiReturned() {
        startup.discard()
        handoverBoundary = VoiceStamp().order
        // Timeout alone cannot make pre-handover data current. Wait for any in-flight
        // operation, or let the foreground collector cancel us on pause or network loss.
        val state = data.first { !it.busy && it.watching == null }
        if (!state.canResumeAccess(pairPrefs.getBoolean("resume", true))) return
        if (app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (state.connected) execute(null, automatic = true) else establish(null, null, automatic = true)
        // The foreground collector keeps the old transport hidden until this read finishes.
        val task = automaticRead
        try {
            data.first { !it.busy || it.readingHistory }
        } catch (e: CancellationException) {
            task?.cancel()
            throw e
        }
    }

    // Register all current lines on the connection already used for reading.
    // The UI can switch tabs without opening ADB or changing any SIM preference.
    private fun observeLines(adb: Kadb, ids: Collection<Identity>, checkpoint: () -> Unit) {
        if (!ImsEvents.visible) return
        ImsEvents.prune(ids.toSet())
        val missing = mutableListOf<Identity>()
        for (id in ids) {
            checkpoint()
            if (!ImsEvents.visible) return
            if (ImsEvents.attached(id)) continue
            if (runCatching { ImsEvents.attach(app, id) }.getOrDefault(false)) continue
            missing += id
        }
        if (missing.isEmpty() || android.os.Build.VERSION.SDK_INT < 34 || !ImsEvents.visible) return
        try {
            EventRequests.submit(missing) { key -> checkpoint(); adb.shell(eventCommand(key)) }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { /* Use the session snapshot if callbacks are unavailable. */ }
    }

    // A configuration change recreates Compose but keeps this ViewModel.
    // Reuse the normal verified return path. Never persist a network handle.
    private var stoppedWifi: android.net.Network? = null
    private var stoppedElapsed = 0L

    internal fun screenRecreated(network: android.net.Network) {
        val known = stoppedWifi
        stoppedWifi = null
        val gap = android.os.SystemClock.elapsedRealtime() - stoppedElapsed
        if (known == network && gap in 0L..QUICK_RETURN_MS) resumeOnWifi(network, gap)
        else execute(null, automatic = true)
    }

    internal fun stopObserving(briefReturn: Boolean = false, network: android.net.Network? = null) {
        pauseResumeCheck()
        val state = data.value
        val brief = briefReturn && retainForReturn(
            app.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true,
            state.connected, state.busy || state.watching != null,
            identities.isNotEmpty() && identities.size == state.lines.size)
        stoppedWifi = network.takeIf { brief }
        stoppedElapsed = android.os.SystemClock.elapsedRealtime()
        ImsEvents.stop(brief)
        poll?.cancel()
        ImsEvents.releaseListeners()
    }

    // Owned by the foreground collector. No service, scheduled work or write retries.
    @Volatile private var validatedOrder = 0L
    internal fun acceptReading(sample: OfflineReading) {
        val latest = ImsEvents.latest.value ?: return
        if (latest.identity != sample.id || latest.order != sample.order || !ImsEvents.attached(sample.id)) return
        if (sample.snapshot.confirmedVoice == 2) validatedOrder = sample.order
        if (sample.snapshot.registered == true) data.update { state ->
            val row = state.lines[sample.id.subId]
            if (row == null || !row.findings.any || !matches(sample.id) || sample.order <= row.voiceOrder) state
            else state.copy(lines = state.lines + (sample.id.subId to row.copy(findings = row.findings.historyOnly())))
        }
    }

    internal suspend fun followWifi(subId: Int, returned: Boolean) {
        if (!returned) return
        val id = identities[subId] ?: return
        val requested = data.value.lines[subId] ?: return
        val boundary = handoverBoundary
        followHandover(android.os.SystemClock::elapsedRealtime, { delay(it) }, returned) {
            val state = data.value
            val port = state.connectPort ?: return@followHandover
            val line = state.lines[subId] ?: return@followHandover
            if (line.voiceOrder != requested.voiceOrder || !ImsEvents.selected(id) || !matches(id) || wifiPowerOff || line.vowifi != true ||
                line.wifiConfirmed(id, ImsEvents.latest.value, validatedOrder) ||
                !missingCallback(ImsEvents.attached(id), ImsEvents.latest.value, id, boundary)) return@followHandover
            try { foregroundSample(id, port, line, null, boundary) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* One fallback only. */ }
        }
    }

    // One foreground read for an incomplete callback, including events after
    // the initial handover window. Never discovers, pairs or writes.
    private val fallbacks = VoiceFallbacks()
    internal suspend fun confirmEvent(event: LiveIms) {
        val id = event.identity
        val before = data.value
        val line = before.lines[id.subId] ?: return
        val port = before.connectPort ?: return
        if (!before.connected || before.busy || before.searching || before.watching != null ||
            identities[id.subId] != id || line.slot != id.slot || ImsEvents.latest.value != event ||
            line.voiceOrder >= event.order) return
        // Coalesce bursts of incomplete callbacks, including on tab selection.
        if (!ImsEvents.selected(id) || !ImsEvents.attached(id) || wifiPowerOff) return
        try { foregroundSample(id, port, line, event) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return }
    }

    // One writer to the foreground state, inside the same lock as the read.
    // The second caller sees the first result before deciding whether to read.
    private suspend fun foregroundSample(id: Identity, port: Int, requested: LineState,
                                         trigger: LiveIms?, boundary: Long = 0L) = withContext(Dispatchers.IO) {
        radioLock.withLock {
            val state = data.value
            val line = state.lines[id.subId] ?: return@withLock
            if (!ImsEvents.selected(id) || !state.connected || state.connectPort != port || state.busy || state.searching ||
                state.watching != null || identities[id.subId] != id ||
                !shouldReadVoice(line, requested, id, ImsEvents.latest.value, trigger, wifiPowerOff, validatedOrder)) return@withLock
            if (trigger == null && !missingCallback(ImsEvents.attached(id), ImsEvents.latest.value, id, boundary)) return@withLock
            if (win.tshm.signalims.updates.Updater.pendingInstall(app)) return@withLock
            val context = currentCoroutineContext()
            fun publish(): Boolean {
                val fresh = readLine(id, port, line, context)
                context.ensureActive()
                return !wifiPowerOff && identities[id.subId] == id && ImsEvents.selected(id) &&
                    (trigger == null || (ImsEvents.attached(id) && ImsEvents.latest.value == trigger)) &&
                    data.compareAndSet(state, state.copy(lines = state.lines + (id.subId to fresh)))
            }
            if (trigger == null) {
                publish()
                return@withLock
            }
            if (!ImsEvents.attached(id)) return@withLock
            fallbacks.attempt(trigger, line, monotonicMs(), ::publish)
        }
    }

    private suspend fun sampleLine(id: Identity, port: Int, line: LineState) = withContext(Dispatchers.IO) {
        radioLock.withLock { readLine(id, port, line, currentCoroutineContext()) }
    }

    private fun readLine(id: Identity, port: Int, line: LineState, context: kotlin.coroutines.CoroutineContext): LineState {
        if (id !in app.activeLines()) throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
        val start = VoiceStamp()
        // A voice callback must not wait for a registry or radio-log scan.
        // Leave the full diagnosis uncached until a complete read succeeds.
        val (live, modes, services) = withDevice(app, port, { context.ensureActive() }) { adb ->
            Device(app, adb, id).details(start.order)
        }
        val stamp = start
        if (id !in app.activeLines()) throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
        val policy = app.voicePolicy(id.subId)
        return line.withReadback(live, RecoveryStore(app, id).load(), app.idle(), policy.available, stamp)
            .copy(serviceSample = services, homeMode = modes.home, roamingMode = modes.roaming, findings = NetworkFindings(), confirmedPolicy = policy.confirmed, voiceOnly = true, nrMode = policy.nrMode)
            .guardVoice(id, line, ImsEvents.latest.value)
    }

    // Explicit, read-only capability check. Neither submit a profile request nor reset IMS.
    internal fun checkSupport(subId: Int, slot: Int) = execute(null, owner = subId) { adb ->
        val id = currentId(subId, slot)
        if (!app.idle() || android.os.Build.VERSION.SDK_INT < 34) throw ControlError(localized(R.string.access_check_unavailable, "Проверка недоступна."))
        val report = probeBridge.run(id) { key ->
            val result = adb.shell(supportCommand(key))
            if (result.exitCode != 0) throw ControlError(localized(R.string.access_android_check_could_not_start_profile, "Не удалось запустить проверку Android. Профиль не менялся."))
            result.output
        }
        if (id in app.activeLines()) data.update { it.copy(diagnostics = mapOf(subId to report)) }
    }

    internal fun unlock(subId: Int, line: LineState, target: Plan, remember: Boolean, direct: Boolean) {
        val previous = if (line.profileMissing) null else Plan.decode(line.profileCode)
        val restart = needsImsRestart(previous, target, Settings(line.volte == true, line.vowifi == true), direct)
        execute(null, if (restart) subId else null, owner = subId) { adb ->
            val id = currentId(subId, line.slot)
            val initial = Settings(line.volte ?: throw ControlError(NoticeKind.STALE),
                line.vowifi ?: throw ControlError(NoticeKind.STALE))
            val base = line.profileBase ?: throw ControlError(NoticeKind.STALE)
            val device = Device(app, adb, id)
            val profiles = ProfileFile(app, id)
            val calls = RecoveryStore(app, id)
            val missing = if (line.profileMissing) {
                val saved = profiles.load() ?: throw ControlError(NoticeKind.STALE)
                if (saved.initial != line.initialCalls || saved.pending != line.profilePending ||
                    (saved.applied?.code ?: 0) != line.profileCode || (saved.next?.code ?: 0) != line.nextCode)
                    throw ControlError(NoticeKind.STALE)
                saved
            } else null
            val carrier = ProfileDevice(app, adb, id, line.shownExtension)
            val activation = Activation(carrier, profiles, device, calls)
            val optedIn = boot.enabled(id)
            val oldProfile = profiles.load()
            val oldCalls = calls.load()
            boot.pauseEdit(id)
            try {
                if (direct) {
                    activation.available(target, base, initial, line.restore, missing, app.availableVoice(subId))
                } else {
                    activation.apply(previous, target, base, initial, line.restore, missing, startClean = line.cleanStart())
                }
                boot.set(id, remember && (!direct || calls.load() != null))
                if (restart) device.restartIms()
                failures.edit().remove(id.fileName).apply()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (optedIn && boot.paused(id)) {
                    // Failure to verify (including a lost connection) must leave recovery paused.
                    val intact = try {
                        id in app.activeLines() &&
                            previousVerified(oldProfile, oldCalls, base, initial, profiles, calls, carrier, device)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { false }
                    if (intact) boot.set(id, true)
                }
                val message = when (e) {
                    is SettingIgnored -> localized(R.string.access_android_left_1_off_check_call, "Android оставил ${e.service} выключенным. Проверьте настройки звонков и регистрацию IMS.", e.service)
                    is ControlError -> e.message
                    else -> null
                } ?: localized(R.string.access_changes_unconfirmed_refresh_before_trying_again, "Нет подтверждения записи. Обновите данные перед следующей попыткой.")
                failures.edit().putString(id.fileName, e.notice().encode()).apply()
                if (e is SettingIgnored && restart) device.restartIms()
                throw ControlError(message)
            }
        }
    }

    internal fun reconnect(subId: Int, line: LineState) =
        execute(localized(R.string.access_ims_restart_request_accepted, "Запрос перезапуска IMS принят."), subId) { adb ->
            val id = currentId(subId, line.slot)
            Device(app, adb, id).restartIms()
        }

    internal fun resetProfile(subId: Int, line: LineState) =
        execute(localized(R.string.access_original_profile_and_call_settings_verified, "Исходный профиль и переключатели проверены. Автоприменение отключено."), owner = subId) { adb ->
            val id = currentId(subId, line.slot)
            val store = ProfileFile(app, id)
            val record = store.load() ?: throw ControlError(NoticeKind.STALE)
            if (record.base != line.profileBase || (record.pending && !line.profilePending) ||
                (record.applied?.code ?: 0) != line.profileCode) throw ControlError(NoticeKind.STALE)
            val profile = ProfileDevice(app, adb, id)
            val observed = profile.inspect(record)
            if (observed.changedExtension != line.changedExtension ||
                (observed.changedExtension != null && (record.extension != line.extensionBase ||
                    record.initial != line.initialCalls || (record.next?.code ?: 0) != line.nextCode)))
                throw ControlError(NoticeKind.STALE)
            if (observed.base != null && observed.base != record.base) throw ControlError(NoticeKind.STALE)
            boot.set(id, false)
            val calls = RecoveryStore(app, id)
            val callsChanged = calls.load()?.let {
                if (line.restore != it.original || (line.changedExtension != null && it.original != record.initial))
                    throw ControlError(NoticeKind.CONFLICT)
                Transaction(Device(app, adb, id), calls).rollback(it.original)
            } == true
            val reverted = ProfileTransaction(profile, store).rollback(record, line.changedExtension)
            if (reverted) failures.edit().remove(id.fileName).apply()
            if (callsChanged || observed.plan?.affectsIms() == true) Device(app, adb, id).restartIms()
            if (!reverted)
                throw ControlError(localized(R.string.access_profile_restored_check_android_call_settings, "Профиль восстановлен. Проверьте настройки звонков в Android."))
        }

    fun restoreCalls(subId: Int, line: LineState) =
        execute(localized(R.string.access_call_settings_restored, "Настройки звонков восстановлены."), subId) { adb ->
            val id = currentId(subId, line.slot)
            val target = line.restore ?: throw ControlError(NoticeKind.CONFLICT)
            val store = RecoveryStore(app, id)
            if (line.profileSaved || ProfileFile(app, id).load() != null ||
                ProfileDevice(app, adb, id).inspect(null) != Check(null, line.profileBase) ||
                store.load()?.original != target) throw ControlError(NoticeKind.STALE)
            val device = Device(app, adb, id)
            if (device.read() != Settings(line.volte == true, line.vowifi == true))
                throw ControlError(NoticeKind.CONFLICT)
            boot.set(id, false)
            if (Transaction(device, store).rollback(target)) device.restartIms()
        }

    fun setAutoRestore(subId: Int, slot: Int, enabled: Boolean) =
        execute(if (enabled) localized(R.string.access_automatic_restore_enabled_for_this_sim, "Восстановление включено для этой SIM.") else localized(R.string.access_automatic_restore_disabled, "Восстановление выключено."), owner = subId) { adb ->
            val id = currentId(subId, slot)
            if (enabled) {
                val record = RecoveryStore(app, id).load()
                val profile = ProfileFile(app, id).load()
                if (profile == null) ProfileDevice(app, adb, id).inspect(null)
                if ((record == null && profile == null) ||
                    (record != null && (record.pending != null || Device(app, adb, id).read() != record.confirmed)) ||
                    (profile != null && (profile.pending || profile.applied == null ||
                        ProfileDevice(app, adb, id).inspect(profile) != Check(profile.applied))))
                    throw ControlError(localized(R.string.access_confirm_current_sim_settings_first, "Сначала подтвердите текущие настройки SIM."))
            }
            boot.set(id, enabled)
        }

    private fun currentId(subId: Int, slot: Int): Identity {
        // The default-network callback may trail the user's tap.
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        if (wifiPowerOff || cm?.getNetworkCapabilities(cm.activeNetwork)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) != true)
            throw ControlError(localized(R.string.offline_read_only, "Для изменений нужен Wi-Fi"))
        val id = identities[subId]
        if (id == null || id.slot != slot || !sameSubscriptions(identities, app.activeLines())) {
            throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
        }
        return id
    }

    // A reset may briefly expose the old bearer. Prefer a new framework event;
    // a device without a definitive event gets one read, never a repeated write.
    private fun watchRegistration(subId: Int, port: Int) {
        val id = identities[subId] ?: return
        if (!ImsEvents.visible) return
        val baseline = data.value.lines[subId]?.voiceOrder ?: return
        data.update { it.copy(watching = subId) }
        poll = viewModelScope.launch {
            try {
                val event = withTimeoutOrNull(8_000) {
                    ImsEvents.latest.first { it?.identity == id && it.order > baseline &&
                        (it.registered == false || it.registered == true && it.voice != null) }
                }
                if (event != null || !ImsEvents.selected(id) || wifiPowerOff || !matches(id)) return@launch
                val line = data.value.lines[subId] ?: return@launch
                val updated = sampleLine(id, port, line)
                val state = data.value
                if (state.watching == subId && state.lines[subId] == line && matches(id))
                    data.value = state.copy(lines = state.lines + (subId to updated))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                data.update { it.copy(messageSubId = subId, message = localized(R.string.access_ims_check_interrupted_refresh_sim_status, "Проверка IMS прервана. Обновите статус SIM.")) }
            } finally {
                if (poll == coroutineContext[Job]) data.update { it.copy(watching = null) }
            }
        }
    }

    private fun execute(message: String?, watch: Int? = null, owner: Int? = watch, automatic: Boolean = false, operation: ((Kadb) -> Unit)? = null) {
        val old = data.value
        val port = old.connectPort ?: return
        if (!old.connected || old.busy || wifiPowerOff) return
        poll?.cancel()
        data.update { it.copy(busy = true, message = null, watching = null, diagnostics = emptyMap()) }
        val task = viewModelScope.launch {
            try {
                if (operation == null && old.knownPair) {
                    readWithDiscovery(port)
                } else if (session(port, message, owner, operation) && watch != null) watchRegistration(watch, port)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                data.value = when {
                    e is ControlError -> offline(e.message)
                    operation == null -> failedAccess(e)
                    else -> offline(localized(R.string.access_no_confirmation_from_the_phone_reconnect, "Нет подтверждения от телефона. Подключитесь и проверьте результат перед повтором."))
                }
            } finally {
                data.update { it.copy(busy = false, readingHistory = false) }
            }
        }
        if (automatic) automaticRead = task
    }

    private suspend fun readWithDiscovery(port: Int, startup: StartupRead? = null): Boolean =
        readSession(port, discover = {
            withTimeoutOrNull(9000) {
                LocalDiscovery(app).observe(includePairing = false).connectionPort(excluding = port)
            }
        }) { current -> session(current, null, startup = startup) }

    private fun publishStartup(startup: StartupRead, ids: Map<Int, Identity>, id: Identity,
                               row: LineState, checkpoint: () -> Unit) {
        checkpoint()
        if (!sameSubscriptions(ids, app.activeLines()))
            throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
        checkpoint()
        if (wifiPowerOff || !ImsEvents.selected(id)) return
        val first = row.startupVoice(id, true,
            ImsEvents.historyEvents.value[id] ?: ImsEvents.latest.value, startup, monotonicMs())
        // A callback can win the race with the preview. Keep measuring
        // the first current and stable frames without showing that stale row.
        awaitingFrame = StartupFrames(id, startup, first)
        if (first == null) return
        data.update { current ->
            checkpoint()
            if (!current.busy || current.connected || wifiPowerOff || !ImsEvents.selected(id))
                current else current.copy(preview = first)
        }
    }

    private suspend fun session(port: Int, success: String?, owner: Int? = null, action: ((Kadb) -> Unit)? = null,
                                startup: StartupRead? = null): Boolean {
        return withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            val checkpoint = { context.ensureActive() }
            radioLock.withLock {
                if (win.tshm.signalims.updates.Updater.pendingInstall(app)) {
                    data.update { it.copy(messageSubId = null, message = localized(R.string.installer_android_is_already_installing_an_update,
                        "Android уже устанавливает обновление. Проверьте уведомления.")) }
                    return@withContext false
                }
                val connectionStart = monotonicMs()
                var verified = false
                try {
                    withDevice(app, port, checkpoint) { adb ->
                        val connectedAt = monotonicMs()
                        verified = true
                        var accepted = true
                        var note = success
                        try {
                            action?.invoke(adb)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ControlError) {
                            accepted = false
                            note = e.message
                        } catch (_: Exception) {
                            accepted = false
                            note = localized(R.string.access_result_unconfirmed_refresh_sim_status_before, "Результат не подтверждён. Обновите статус SIM перед повтором.")
                        }
                        val simStart = monotonicMs()
                        val ids = app.activeLines().associateBy { it.subId }
                        val simMs = monotonicMs() - simStart
                        val priority = if (startup != null && action == null) ids.values.startupLine(
                            ids.values.firstOrNull(ImsEvents::selected),
                            app.getSharedPreferences("sim_tabs", 0).getString("last", null)) else null
                        val idle by lazy(LazyThreadSafetyMode.NONE) { app.idle() }
                        val samples = ids.readLines(priority,
                            observe = { checkpoint(); observeLines(adb, ids.values, checkpoint) },
                            preview = { id, row ->
                                val verifyStart = monotonicMs()
                                publishStartup(requireNotNull(startup), ids, id, row, checkpoint)
                                android.util.Log.d("SignalTiming", "startupCheck connectMs=${connectedAt - connectionStart} " +
                                    "listMs=$simMs verifyAndPublishMs=${monotonicMs() - verifyStart}")
                            }
                        ) { id ->
                            val record = RecoveryStore(app, id).load()
                            val start = VoiceStamp()
                            checkpoint()
                            val profile = ProfileFile(app, id).load()
                            var problem: String? = null
                            var external = false
                            val readStart = monotonicMs()
                            val output = try { ProfileDevice(app, adb, id).foreground(profile) }
                                catch (e: ControlError) { problem = e.message; null }
                            if (id == priority) android.util.Log.d("SignalTiming",
                                "startupRead foregroundMs=${monotonicMs() - readStart} " + foregroundDurations(output))
                            val (live, modes, services) = try { parseDetails(output.orEmpty(), id, start.order) }
                                catch (_: ControlError) { Triple(null, CallingModes(), null) }
                            val stamp = start
                            checkpoint()
                            val check = try {
                                output?.let { Check.parse(it) }
                            } catch (e: ControlError) {
                                external = e is ExternalProfile
                                problem = e.message
                                null
                            }
                            if (profile != null && check?.base != null && check.base != profile.base)
                                problem = localized(R.string.access_carrier_profile_changed_check_android_sim, "Профиль оператора изменился. Проверьте настройки SIM в Android.")
                            val api = android.os.Build.VERSION.SDK_INT
                            val raw = visibleFailure(failures.getString(id.fileName, null), api)
                            val failure = Notice.decode(raw) ?: if (raw == WRITE_DENIED_MESSAGE)
                                Notice(NoticeKind.LEGACY_DENIED) else null
                            val visible = failure?.takeUnless { it.kind == NoticeKind.LEGACY_DENIED && api >= 34 }
                            val previous = data.value.lines[id.subId]?.takeIf { identities[id.subId] == id }
                            val policy = app.voicePolicy(id.subId, includeExtension = !profile?.extension.hasPlusBase())
                            LineState(id.slot, null, null, null, checkedAt = previous?.checkedAt,
                                extensionBase = profile?.extension ?: policy.extension,
                                shownExtension = policy.extension,
                                changedExtension = check?.changedExtension,
                                voiceOrder = previous?.voiceOrder ?: 0L,
                                profileCode = profile?.applied?.code ?: 0, profileSaved = profile != null,
                                profilePending = profile?.pending == true || check?.effective == false || check?.changedExtension != null,
                                profileBase = profile?.base ?: check?.base, profileError = problem, externalProfile = external,
                                initialCalls = profile?.initial,
                                profileMissing = profile != null && check?.base == profile.base && check.changedExtension == null,
                                nextCode = profile?.next?.code ?: 0,
                                lastFailure = visible?.render(), legacyDenied = visible?.kind == NoticeKind.LEGACY_DENIED,
                                autoPaused = boot.paused(id),
                                autoRestore = boot.enabled(id)).withReadback(live, record, idle, policy.available, stamp)
                                    .copy(serviceSample = services, homeMode = modes.home, roamingMode = modes.roaming,
                                        confirmedPolicy = policy.confirmed,
                                        nrMode = policy.nrMode)
                        }
                        checkpoint()
                        if (ids.values.toSet() != app.activeLines().toSet())
                            throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
                        val before = data.value
                        val rows = samples.mapValues { (sub, line) ->
                            val id = ids.getValue(sub)
                            val previous = before.lines[sub]?.takeIf { identities[sub] == id }
                            val verified = line.guardVoice(id, previous, ImsEvents.historyEvents.value[id] ?: ImsEvents.latest.value)
                            if (line.volte == true || line.vowifi == true)
                                verified.copy(findings = unavailableHistory(id, identities[sub], previous))
                            else verified
                        }
                        val published = ControlState(diagnostics = before.diagnostics.filterKeys { ids[it] != null && ids[it] == identities[it] },
                            connected = true, busy = true, knownPair = true, lines = rows, message = note, messageSubId = owner,
                            autoCount = boot.members().size, connectPort = port, readingHistory = true)
                        checkpoint()
                        identities = ids
                        data.value = published
                        startup?.let { android.util.Log.d("SignalTiming", it.linesReady(monotonicMs(), rows.size)) }
                        checkpoint()
                        val hints = adb.scanFindings(ids.values.filter { id ->
                            val sample = samples.getValue(id.subId)
                            sample.volte == true || sample.vowifi == true
                        }, checkpoint = checkpoint)
                        checkpoint()
                        if (ids.values.toSet() != app.activeLines().toSet())
                            throw ControlError(localized(R.string.access_sim_changed_refresh_the_list, "SIM изменилась. Обновите список."))
                        data.update { current ->
                            if (identities != ids) current else current.withHistory(published, ids, hints, ImsEvents.historyEvents.value)
                        }
                        accepted
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ControlError) {
                    throw e
                } catch (e: Exception) {
                    checkpoint()
                    if (verified) throw ReadFailure(e)
                    throw e
                }
            }
        }
    }
}

// History may arrive after a fresh callback. Merge only with this exact session
// and preserve newer voice observations instead of restoring the earlier rows.
internal fun ControlState.withHistory(published: ControlState, ids: Map<Int, Identity>,
                                      hints: Map<Identity, NetworkFindings>, events: Map<Identity, LiveIms>): ControlState {
    if (!readingHistory || connectPort != published.connectPort) return this
    return copy(lines = lines.mapValues { (sub, row) ->
        val id = ids[sub] ?: return@mapValues row
        val findings = hints[id] ?: return@mapValues row
        val event = events[id]
        if (row !== published.lines[sub] || row.slot != id.slot) row
        else row.copy(findings = if (event?.identity == id && event.order > row.voiceOrder)
            findings.historyOnly() else findings)
    })
}
