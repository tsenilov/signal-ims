package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Switch
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun status(enabled: Boolean) = if (enabled) localized(R.string.toggle_on, "вкл.") else localized(R.string.toggle_off, "выкл.")

@Composable
internal fun SettingRow(
    name: String,
    description: String,
    checked: Boolean?,
    enabled: Boolean,
    inset: Boolean = true,
    changed: Boolean = false,
    active: Boolean = false,
    help: (() -> String)? = null,
    onToggle: (Boolean) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    var explaining by remember(name) { mutableStateOf(false) }
    if (explaining && help != null) HelpDialog(name, { explaining = false }) { Text(help()) }
    val toggle = if (checked == null) Modifier else Modifier.semantics {
        if (help != null) contentDescription = name
        if (changed) stateDescription = (if (checked) localized(R.string.toggle_on_281, "Включено")
            else localized(R.string.toggle_off_282, "Выключено")) + localized(R.string.toggle_not_applied, ", не применено")
    }.toggleable(value = checked, role = Role.Switch, enabled = enabled, onValueChange = onToggle)
    val label = if (help == null) Modifier else Modifier.testTag("help-$name").clickable(
        onClickLabel = localized(R.string.help_about_1, "Пояснение · $name", name)
    ) { explaining = true }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).then(if (help == null) toggle else Modifier)
            .padding(horizontal = if (inset) 18.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).then(label).heightIn(min = 48.dp)
            .padding(end = 10.dp, top = 12.dp, bottom = 12.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (changed) Box(Modifier.padding(end = 8.dp).size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
                    color = if (changed || active) c.primary else c.onSurface)
                if (help != null) Icon(Icons.Outlined.Info, contentDescription = null,
                    modifier = Modifier.padding(start = 6.dp).size(16.dp), tint = c.onSurfaceVariant.copy(alpha = 0.72f))
                if (active) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null,
                        modifier = Modifier.padding(start = 6.dp).size(17.dp).testTag("voice-$name"), tint = c.primary)
                }
            }
            if (description.isNotEmpty()) Text(description, style = MaterialTheme.typography.bodyMedium,
                color = if (active) c.primary else c.onSurfaceVariant,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
        }
        if (checked == null) {
            Text(localized(R.string.editor_unknown, "Нет данных"), style = MaterialTheme.typography.labelLarge)
        } else {
            // Keep the saved switch position legible during a temporary loss of access.
            Switch(checked = checked, onCheckedChange = null, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp).then(if (help != null) toggle else Modifier),
                colors = SwitchDefaults.colors(
                    disabledCheckedTrackColor = c.onSurfaceVariant.copy(alpha = 0.72f).compositeOver(c.surfaceContainer),
                    disabledCheckedThumbColor = c.surface,
                    disabledUncheckedTrackColor = c.surfaceContainerHigh,
                    disabledUncheckedBorderColor = c.outline.copy(alpha = 0.62f).compositeOver(c.surfaceContainer),
                    disabledUncheckedThumbColor = c.onSurfaceVariant.copy(alpha = 0.54f).compositeOver(c.surfaceContainerHigh),
                ))
        }
    }
}
