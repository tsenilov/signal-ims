package win.tshm.signalims.ui

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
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

// Same negative status delivered repeatedly is one attempt. Don't poll on a timer
// or keep a service alive. Drop transient evidence after a handover or leaving the page.
@Composable
internal fun registrationHints(id: Identity?, active: Boolean, controller: ImsController): NetworkFindings {
    val owner = LocalLifecycleOwner.current
    var result by remember(id, active, owner) { mutableStateOf(NetworkFindings()) }
    LaunchedEffect(id, active, owner) {
        if (id == null || !active) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                delay(1200)
                result = controller.explainRegistration(id)
                if (result.any) delay(300_000)
            } finally { result = NetworkFindings() }
        }
    }
    return result
}
