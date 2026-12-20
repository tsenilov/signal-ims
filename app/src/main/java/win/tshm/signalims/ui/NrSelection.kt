package win.tshm.signalims.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import win.tshm.signalims.R
import win.tshm.signalims.control.NR_MODE_MASK
import win.tshm.signalims.control.Option
import win.tshm.signalims.localized

internal val nrModes = listOf(Option.NR_BOTH, Option.NR_NSA, Option.NR_SA)

internal fun selectNrMode(draft: Int, mode: Option?): Int {
    require(mode == null || mode in nrModes)
    return (draft and NR_MODE_MASK.inv()) or (mode?.bit ?: 0)
}

internal fun warnNsaVoice(mask: Int) =
    mask and Option.NR_NSA.bit != 0 && mask and Option.NR.bit != 0

internal val nrLimit get() = localized(R.string.network_nr_limit,
    "Для 5G нужны поддержка телефона, подходящий тариф и покрытие. При выборе одного режима 5G может стать доступен реже.")
internal val nrVoiceWarning get() = localized(R.string.network_nr_nsa_voice,
    "Для VoNR нужен 5G SA. Если выбрать только NSA, звонки могут идти через 4G.")

// Choosing the operator removes our override. The effective carrier policy is
// shown separately in diagnostics and must never preselect a custom mode.
@Composable
internal fun NrSelection(draft: Int, initial: Int, enabled: Boolean, change: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val selected = draft and NR_MODE_MASK
    val changed = (draft xor initial) and NR_MODE_MASK != 0
    Column(Modifier.fillMaxWidth().selectableGroup().testTag("nrModes").padding(vertical = 4.dp)) {
        for (mode in listOf<Option?>(null) + nrModes) {
            val current = selected == (mode?.bit ?: 0)
            val label = mode?.title ?: localized(R.string.editor_carrier_default, "По умолчанию у оператора")
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .testTag("mode-" + (mode?.name ?: "carrier"))
                .selectable(current, role = Role.RadioButton, enabled = enabled,
                    onClick = { change(selectNrMode(draft, mode)) })
                .padding(horizontal = 18.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    val suffix = if (current && changed) localized(R.string.toggle_not_applied, ", не применено") else ""
                    Text(label + suffix, style = t.titleMedium, color = if (current && enabled) c.primary else c.onSurface)
                    if (mode != null) Text(mode.hint, style = t.bodyMedium, color = c.onSurfaceVariant)
                }
                RadioButton(selected = current, enabled = enabled, onClick = null,
                    modifier = Modifier.width(52.dp))
            }
        }
        if (warnNsaVoice(draft)) Text(nrVoiceWarning, Modifier.testTag("nsaVoiceWarning")
            .padding(start = 18.dp, end = 18.dp, bottom = 10.dp), style = t.bodyMedium, color = c.primary)
    }
}
