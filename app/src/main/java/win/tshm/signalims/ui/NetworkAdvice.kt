package win.tshm.signalims.ui

import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import win.tshm.signalims.localized

// The compact card describes the present network only. Historical rejections
// and their timestamps remain available under Diagnosis.
internal fun NetworkFindings.summary(oldLte: Boolean, oldWifi: Boolean): String = buildList {
    val stale = localized(R.string.no_fresh_result, "Нет свежих данных")
    if (noLteVoice) add(if (oldLte) "VoLTE · $stale"
        else localized(R.string.no_voice_lte, "VoLTE недоступен в текущей сети."))
    if (wifiUnknown) add(if (oldWifi) "VoWiFi · $stale"
        else localized(R.string.no_voice_wifi, "При подключении VoWiFi сеть не распознала абонента."))
}.joinToString("\n")

internal fun LineState.enabledCalls(): Int =
    availableVoice and Settings(volte == true, vowifi == true).bits


// Only update a stale label at the age boundary. This timer does not touch the radio.
@Composable
internal fun staleFinding(at: Long?): Boolean {
    if (at == null) return true
    var old by remember(at) { mutableStateOf(isOldFinding(at, System.currentTimeMillis())) }
    LaunchedEffect(at) {
        if (!old) {
            delay((at + 600_000L - System.currentTimeMillis()).coerceIn(0L, 600_000L))
            old = true
        }
    }
    return old
}

@Composable
internal fun findingLabel(at: Long?, old: Boolean): String {
    val stale = localized(R.string.no_fresh_result, "Нет свежих данных")
    if (at == null) return stale
    val time = sampleTime(at)
    if (!old) return time
    val date = android.text.format.DateFormat.getDateFormat(androidx.compose.ui.platform.LocalContext.current)
    val day = if (android.text.format.DateUtils.isToday(at)) "" else date.format(java.util.Date(at)) + " "
    return "$day$time · $stale"
}

internal fun Diagnosis.canContactCarrier() = issue == null && !paused && voice?.registered == false &&
    allowed != null && volte != null && vowifi != null && allowed and Settings(volte, vowifi).bits != 0

internal fun Diagnosis.partialFailure(now: Long): ImsFailure? {
    if (issue != null || paused || previousOnly || voice?.registered != true || voice.wifiVoice != true ||
        voice.lteVoice == true || volte != true || allowed == null || allowed and 1 == 0) return null
    return network.recentLteFailures(now).firstOrNull()
}

// Explicit clipboard action only. No raw carrier name, subscription ID, logs or phone number.
internal fun Diagnosis.supportText(now: Long = System.currentTimeMillis()): String {
    val partial = partialFailure(now)
    if (!canContactCarrier() && partial == null) return ""
    val enabled = requireNotNull(allowed) and Settings(volte == true, vowifi == true).bits
    return buildList {
        if (partial != null) add(localized(R.string.request_mobile_ims,
            "VoWiFi работает. Проверьте, пожалуйста, доступ к IMS и VoLTE по мобильной сети для моего номера."))
        else add(localized(R.string.request_ims, "Здравствуйте! Проверьте, пожалуйста, подключены ли IMS, VoLTE и VoWiFi на моём номере. Телефон не регистрируется в IMS."))
        for ((bit, name) in listOf(1 to "VoLTE", 2 to "VoWiFi")) {
            if (enabled and bit != 0) add(name + " · " + localized(R.string.policy_on, "Вкл."))
        }
        val observed = network.forCalls(enabled)
        fun stamp(at: Long?) = if (at == null) "" else " · " +
            java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                .withNano(0).toString().replace('T', ' ')
        if (observed.noLteVoice) add("VOPS_NOT_SUPPORTED" + stamp(observed.lteAt))
        if (observed.wifiUnknown) add("IWLAN_USER_UNKNOWN" + stamp(observed.wifiAt))
        val failure = partial ?: observed.recentLteFailures(now).firstOrNull()
        if (failure != null) {
            add(failure.routeName() + stamp(failure.at))
            if (failure.cause != SetupCause.OTHER) add(failure.cause.name)
            failure.retryAt()?.let {
                val target = stamp(it).removePrefix(" · ")
                add(localized(R.string.retry_estimate, "Ориентировочный повтор · $target", target))
            }
        }
    }.joinToString("\n")
}

// The failure or the check can expire between composition and the tap.
internal fun Diagnosis.copySupport(now: Long, write: (String) -> Unit): Boolean {
    if (readingAge(now - at, previousOnly) != ReadingAge.CURRENT ||
        readingAge(now - settingsAt, previousOnly) != ReadingAge.CURRENT) return false
    val text = supportText(now)
    if (text.isBlank()) return false
    write(text)
    return true
}
