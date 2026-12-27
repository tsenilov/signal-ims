package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import java.util.Date
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import win.tshm.signalims.localized

internal fun ImsFailure.routeName() = if (route == SetupRoute.WIFI_TO_CELL)
    "Wi-Fi → " + localized(R.string.sim_mobile_network, "Мобильная сеть") else route.label

internal fun ImsFailure.retryAt(): Long? = retryMs?.takeIf {
    at > 0 && it in 1..604_800_000L && at <= Long.MAX_VALUE - it
}?.let { at + it }

// A past estimate says nothing about whether Android actually retried.
internal fun retryLabel(until: Long, now: Long, target: String): String =
    if (now >= until) localized(R.string.retry_elapsed, "Расчётное время повтора прошло · $target", target)
    else localized(R.string.retry_estimate, "Ориентировочный повтор · $target", target)

internal fun retryDisplayDelay(remaining: Long, active: Boolean): Long = when {
    remaining <= 0L -> 0L
    !active -> remaining
    else -> (remaining - 1) % 60_000L + 1
}

@Composable
private fun RetryTime(until: Long, active: Boolean) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val date = android.text.format.DateFormat.getDateFormat(context).format(Date(until))
    val target = date + " · " + sampleTime(until)
    var now by remember(until) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(until, owner, active) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                now = System.currentTimeMillis()
                val wait = retryDisplayDelay(until - now, active)
                if (wait == 0L) break
                delay(wait)
            }
        }
    }
    val pending = active && now < until
    Text(retryLabel(until, now, target), style = MaterialTheme.typography.bodyMedium,
        color = if (pending) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    if (pending) {
        val minutes = (until - now + 59_999L) / 60_000L
        val time = "%d:%02d".format(minutes / 60, minutes % 60)
        Text(if (minutes == 1L) stringResource(R.string.retry_last_minute)
            else stringResource(R.string.retry_remaining, time),
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun FailureRow(failure: ImsFailure, active: Boolean = false) {
    val context = LocalContext.current
    val date = android.text.format.DateFormat.getDateFormat(context).format(Date(failure.at))
    val reason = when (failure.cause) {
        SetupCause.MISSING_UNKNOWN_APN -> R.string.setup_apn
        SetupCause.IWLAN_USER_UNKNOWN -> if (failure.route == SetupRoute.WIFI) R.string.no_voice_wifi else R.string.setup_unknown
        SetupCause.USER_AUTHENTICATION -> R.string.setup_access
        SetupCause.SERVICE_OPTION_NOT_SUBSCRIBED -> R.string.setup_subscription
        else -> R.string.setup_unknown
    }
    var expanded by remember(failure) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("failureEvent")
        .semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(failure.routeName() + " · " + date + " · " + sampleTime(failure.at),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium)
        failure.retryAt()?.let { RetryTime(it, active) }
        if (failure.cause != SetupCause.OTHER) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("failureCodes")) {
                Text(stringResource(if (expanded) R.string.diagnosis_hide_codes else R.string.diagnosis_show_codes))
            }
            if (expanded) Text(failure.cause.name, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// A working Wi-Fi bearer can coexist with a rejected mobile IMS setup.
// Never infer LTE registration from the network's voice support flag.
@Composable
internal fun MobileEvidence(report: Diagnosis, now: Long, fresh: Boolean, action: @Composable () -> Unit) {
    val network = report.network
    val lte = report.voice?.lteVoice == true && report.voice.registered == true
    val failures = network.recentLteFailures(now).takeUnless { lte }.orEmpty()
    val last = failures.firstOrNull()
    val support = fresh && network.lteSupported
    val active = fresh && report.volte == true && (report.allowed ?: 0) and 1 != 0
    if (!support && last == null) return
    SettingsGroup(stringResource(if (last?.route == SetupRoute.WIFI_TO_CELL)
        R.string.sim_mobile_network else R.string.mobile_evidence)) {
        if (support) Text(stringResource(R.string.network_supports_lte_voice),
            Modifier.testTag("lteSupport"), style = MaterialTheme.typography.bodyMedium)
        if (last != null) {
            if (support) HorizontalDivider()
            Text(stringResource(R.string.last_attempt), style = MaterialTheme.typography.titleSmall)
            FailureRow(last, active = active)
            if (last.retryAt() == null) Text(stringResource(R.string.retry_missing),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (active && now - last.at in 0L until FRESH_MS) {
                Text(stringResource(R.string.setup_help), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                action()
            }
        }
    }
}
