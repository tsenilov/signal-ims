package win.tshm.signalims.ui

import android.content.Intent
import android.provider.Settings
import android.telephony.SubscriptionManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R

// ImsMmTelManager.WIFI_MODE_* values. A preference does not confirm registration.
@StringRes
internal fun preferenceLabel(value: Int?) = when (value) {
    0 -> R.string.route_wifi_only
    1 -> R.string.route_mobile
    2 -> R.string.route_wifi
    else -> R.string.editor_unknown
}

internal fun callingSettings(subId: Int): Array<Intent> {
    require(SubscriptionManager.isValidSubscriptionId(subId))
    // Some releases show both subscriptions in the Wi-Fi calling screen.
    // Always include the requested SIM, and never send these extras to third parties.
    return arrayOf("android.settings.WIFI_CALLING_SETTINGS", Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
        .map { action ->
            Intent(action).setPackage("com.android.settings")
                .putExtra(Settings.EXTRA_SUB_ID, subId)
                .putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, subId)
        }.toTypedArray()
}

@Composable
internal fun CallingPreference(subId: Int, home: Int?, roaming: Int?) {
    if (!SubscriptionManager.isValidSubscriptionId(subId)) return
    val context = LocalContext.current
    var unavailable by remember(subId) { mutableStateOf(false) }
    SettingsGroup(stringResource(R.string.route_title)) {
        for ((key, value) in listOf(R.string.route_home to home, R.string.route_roaming to roaming)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(key), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(preferenceLabel(value)), Modifier.weight(1.3f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        Text(stringResource(R.string.route_note), Modifier.padding(top = 6.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = {
            unavailable = !context.openSettings(*callingSettings(subId))
        }, modifier = Modifier.testTag("chooseCallRoute")) {
            Text(stringResource(R.string.route_choose))
        }
        if (unavailable) Text(stringResource(R.string.about_open_phone_settings_manually_names_vary),
            style = MaterialTheme.typography.bodyMedium)
    }
}
