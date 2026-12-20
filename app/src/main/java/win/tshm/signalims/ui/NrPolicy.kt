package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.localized

internal typealias NrPolicy = win.tshm.signalims.control.NrMode

internal fun nrPolicy(modes: IntArray?) = win.tshm.signalims.control.nrMode(modes)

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
            NrGuide(title, nr)
        }
    }
}
