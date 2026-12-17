package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun DemoScreen(modifier: Modifier, onExit: () -> Unit) {
    var selected by rememberSaveable { mutableStateOf(DemoSim.FIRST) }
    var saved by rememberSaveable(stateSaver = DemoSettings.saver) { mutableStateOf(DemoSettings()) }
    var draft by rememberSaveable(stateSaver = DemoSettings.saver) { mutableStateOf(saved) }
    var reviewing by rememberSaveable { mutableStateOf(false) }
    var exiting by rememberSaveable { mutableStateOf(false) }
    val notices = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val count = DemoSim.entries.sumOf { draft.changesSince(saved, it).size }
    val back = {
        if (count > 0 || saved != DemoSettings()) exiting = true else onExit()
    }
    BackHandler(onBack = back)
    Box(modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, localized(R.string.demo_home, "На главный экран"))
                }
                Text(
                    localized(R.string.demo_demo_mode, "Деморежим"),
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                localized(R.string.demo_both_sims_are_simulated_changes_last, "Обе SIM учебные. Изменения действуют до выхода из деморежима."),
                Modifier.padding(horizontal = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            SimSelector(selected, onSelect = { selected = it })
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Feature.entries.forEach { feature ->
                    FeatureRow(
                        feature = feature,
                        checked = feature in draft[selected],
                        enabled = feature != Feature.ROAMING || Feature.WIFI in draft[selected],
                        onChange = {
                            notices.currentSnackbarData?.dismiss()
                            draft = draft.toggle(selected, feature)
                        },
                    )
                }
            }
            Button(
                onClick = { reviewing = true },
                enabled = count > 0,
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            ) {
                Text(if (count > 0) localized(R.string.demo_review_changes_1, "Проверить изменения ($count)", count) else localized(R.string.demo_no_changes, "Нет изменений"))
            }
            if (count > 0) {
                TextButton(onClick = { draft = saved }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(localized(R.string.demo_discard_all_changes, "Отменить все правки"))
                }
            }
        }
        SnackbarHost(notices, Modifier.align(Alignment.BottomCenter))
    }
    if (reviewing) {
        ReviewDialog(
            saved = saved,
            draft = draft,
            onDismiss = { reviewing = false },
            onConfirm = {
                saved = draft
                reviewing = false
                scope.launch { notices.showSnackbar(localized(R.string.demo_demo_updated_your_phone_settings_are, "Пример обновлён. Настройки телефона остались прежними.")) }
            },
        )
    }
    if (exiting) {
        AlertDialog(
            onDismissRequest = { exiting = false },
            title = { Text(localized(R.string.demo_leave_demo_mode, "Выйти из деморежима?")) },
            text = {
                Text(
                    localized(R.string.demo_both_demo_sims_will_reset_next, "При следующем открытии у обеих учебных SIM будут исходные настройки."),
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = { TextButton(onClick = onExit) { Text(localized(R.string.demo_leave, "Выйти")) } },
            dismissButton = { TextButton(onClick = { exiting = false }) { Text(localized(R.string.demo_stay, "Остаться")) } },
        )
    }
}

@Composable
private fun SimSelector(selected: DemoSim, onSelect: (DemoSim) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DemoSim.entries.forEach { sim ->
            val active = selected == sim
            Surface(
                modifier = Modifier.weight(1f),
                shape = if (active) RoundedCornerShape(28.dp) else RoundedCornerShape(14.dp),
                color = if (active) colors.secondaryContainer else colors.surfaceContainerHigh,
                contentColor = if (active) colors.onSecondaryContainer else colors.onSurface,
            ) {
                Row(
                    Modifier.selectable(active, role = Role.RadioButton, onClick = { onSelect(sim) })
                        .heightIn(min = 52.dp).padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (active) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp))
                    Text(sim.label, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun FeatureRow(feature: Feature, checked: Boolean, enabled: Boolean, onChange: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val top = if (feature == Feature.entries.first()) 24.dp else 5.dp
    val bottom = if (feature == Feature.entries.last()) 24.dp else 5.dp
    Surface(
        color = colors.surfaceContainer,
        shape = RoundedCornerShape(top, top, bottom, bottom),
    ) {
        Row(
            Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch) { onChange() }
                .padding(horizontal = 18.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    feature.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                )
                Text(
                    if (enabled) feature.description else localized(R.string.demo_enable_vowifi_first, "Сначала включите VoWiFi"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
private fun ReviewDialog(
    saved: DemoSettings,
    draft: DemoSettings,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localized(R.string.demo_demo_changes, "Изменения в примере")) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(localized(R.string.demo_phone_settings_will_not_change, "Настройки телефона не изменятся."))
                DemoSim.entries.forEach { sim ->
                    val changes = draft.changesSince(saved, sim)
                    if (changes.isNotEmpty()) {
                        Text(
                            sim.label,
                            modifier = Modifier.padding(top = 8.dp).semantics { heading() },
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        changes.forEach { feature ->
                            val verb = if (feature in draft[sim]) localized(R.string.restore_enable, "Включить") else localized(R.string.demo_turn_off, "Выключить")
                            Text("$verb · ${feature.title}")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(localized(R.string.demo_update_demo, "Обновить пример")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(localized(R.string.demo_back, "Назад")) } },
    )
}
