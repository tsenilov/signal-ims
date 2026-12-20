package win.tshm.signalims.ui

import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import win.tshm.signalims.localized

internal fun NetworkFindings.reasons(codes: Boolean = false): String = buildList {
    if (noLteVoice) add(localized(R.string.no_voice_lte, "VoLTE недоступен в текущей сети.") +
        if (codes) " (VOPS_NOT_SUPPORTED)" else "")
    if (wifiUnknown) add(localized(R.string.no_voice_wifi, "При подключении VoWiFi сеть не распознала абонента.") +
        if (codes) " (IWLAN_USER_UNKNOWN)" else "")
}.joinToString("\n")

internal fun LineState.enabledCalls(): Int =
    availableVoice and Settings(volte == true, vowifi == true).bits


// Only update a stale label at the age boundary. This timer does not touch the radio.
@Composable
internal fun findingLabel(at: Long?): String {
    if (at == null) return ""
    var old by remember(at) { mutableStateOf(isOldFinding(at, System.currentTimeMillis())) }
    LaunchedEffect(at) {
        if (!old) {
            delay((at + 600_000L - System.currentTimeMillis()).coerceIn(0L, 600_000L))
            old = true
        }
    }
    val time = sampleTime(at)
    if (!old) return time
    val date = android.text.format.DateFormat.getDateFormat(androidx.compose.ui.platform.LocalContext.current)
    return date.format(java.util.Date(at)) + " " + time + " · " +
        localized(R.string.no_fresh_result, "Нет свежих данных")
}

internal fun Diagnosis.canContactCarrier() = issue == null && !paused && voice?.registered == false &&
    allowed != null && volte != null && vowifi != null && allowed and Settings(volte, vowifi).bits != 0

// Explicit clipboard action only. No raw carrier name, subscription ID, logs or phone number.
internal fun Diagnosis.supportText(): String {
    if (!canContactCarrier()) return ""
    val enabled = requireNotNull(allowed) and Settings(volte == true, vowifi == true).bits
    return buildList {
        add(localized(R.string.request_ims, "Здравствуйте! Проверьте, пожалуйста, подключены ли IMS, VoLTE и VoWiFi на моём номере. Телефон не регистрируется в IMS."))
        for ((bit, name) in listOf(1 to "VoLTE", 2 to "VoWiFi")) {
            if (enabled and bit != 0) add(name + " · " + localized(R.string.policy_on, "Вкл."))
        }
        val observed = network.forCalls(enabled)
        fun stamp(at: Long?) = if (at == null) "" else " · " +
            java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                .withNano(0).toString().replace('T', ' ')
        if (observed.noLteVoice) add("VOPS_NOT_SUPPORTED" + stamp(observed.lteAt))
        if (observed.wifiUnknown) add("IWLAN_USER_UNKNOWN" + stamp(observed.wifiAt))
    }.joinToString("\n")
}
