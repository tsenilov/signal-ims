package win.tshm.signalims.ui

import android.telephony.CarrierConfigManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.localized

// The effective carrier policy can include Android defaults. Never infer
// coverage, IMS registration or modem capability from an allowed mode.
internal enum class NrPolicy { Unknown, Disabled, Nsa, Sa, Both }

internal fun nrPolicy(modes: IntArray?): NrPolicy {
    if (modes == null) return NrPolicy.Unknown
    var nsa = false
    var sa = false
    for (mode in modes) when (mode) {
        CarrierConfigManager.CARRIER_NR_AVAILABILITY_NSA -> nsa = true
        CarrierConfigManager.CARRIER_NR_AVAILABILITY_SA -> sa = true
        else -> return NrPolicy.Unknown
    }
    return when {
        nsa && sa -> NrPolicy.Both
        nsa -> NrPolicy.Nsa
        sa -> NrPolicy.Sa
        else -> NrPolicy.Disabled
    }
}

internal val NrPolicy.label: String get() = when (this) {
    NrPolicy.Unknown -> localized(R.string.editor_unknown, "Нет данных")
    NrPolicy.Disabled -> localized(R.string.policy_disabled, "Отключено")
    NrPolicy.Nsa -> "5G NSA"
    NrPolicy.Sa -> "5G SA"
    NrPolicy.Both -> "5G NSA + SA"
}

@Composable
internal fun NrPolicyGroup(nr: NrPolicy) {
    val title = localized(R.string.nr_in_profile, "Режимы 5G в профиле SIM")
    SettingsGroup(title) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(nr.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            HelpButton(title, localized(R.string.nr_help,
                "NSA использует 4G, SA работает самостоятельно. Доступные режимы профиля не подтверждают подключение к 5G или работу VoNR."))
        }
    }
}
