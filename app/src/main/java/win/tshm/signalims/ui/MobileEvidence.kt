package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.control.*
import java.util.Date

@Composable
internal fun FailureRow(failure: ImsFailure) {
    val context = LocalContext.current
    val date = android.text.format.DateFormat.getDateFormat(context).format(Date(failure.at))
    val reason = when (failure.cause) {
        SetupCause.MISSING_UNKNOWN_APN -> R.string.setup_apn
        SetupCause.IWLAN_USER_UNKNOWN -> if (failure.route == SetupRoute.WIFI) R.string.no_voice_wifi else R.string.setup_unknown
        SetupCause.USER_AUTHENTICATION, SetupCause.SERVICE_OPTION_NOT_SUBSCRIBED -> R.string.setup_access
        else -> R.string.setup_unknown
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(failure.route.label + " · " + date + " · " + sampleTime(failure.at),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium)
        failure.retryMs?.let {
            Text(stringResource(R.string.retry_reported, android.text.format.DateUtils.formatElapsedTime(it / 1000)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (failure.cause != SetupCause.OTHER) Text(failure.cause.name, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// A working Wi-Fi bearer can coexist with a rejected mobile IMS setup.
// Never infer LTE registration from the network's voice support flag.
@Composable
internal fun MobileEvidence(report: Diagnosis, now: Long, fresh: Boolean) {
    val network = report.network
    val lte = report.voice?.lteVoice == true && report.voice.registered == true
    val failures = network.recentLteFailures(now).takeUnless { lte }.orEmpty()
    val last = failures.firstOrNull()
    val support = fresh && network.lteSupported
    if (!support && last == null) return
    SettingsGroup(stringResource(R.string.mobile_evidence)) {
        if (support) Text(stringResource(R.string.network_supports_lte_voice),
            Modifier.testTag("lteSupport"), style = MaterialTheme.typography.bodyMedium)
        if (last != null) {
            FailureRow(last)
            val first = network.failures.lastOrNull {
                it.route != SetupRoute.WIFI && it.cause == SetupCause.MISSING_UNKNOWN_APN &&
                    it.at > (network.lastLteSuccess ?: 0L) && it.at < last.at && now - it.at in 0..86_400_000L
            }
            if (first != null) {
                HorizontalDivider()
                FailureRow(first)
            }
            Text(stringResource(R.string.setup_help), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
