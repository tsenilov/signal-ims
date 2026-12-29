package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import win.tshm.signalims.asciiDigits
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import win.tshm.signalims.MainActivity
import win.tshm.signalims.control.ControlState
import win.tshm.signalims.control.ImsController

private const val SETTINGS_KEY = ":settings:fragment_args_key"
private const val WIRELESS_TOGGLE = "toggle_adb_wireless"

internal fun developerSettings() = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
    putExtra(SETTINGS_KEY, WIRELESS_TOGGLE)
    putExtra(":settings:show_fragment_args", Bundle().apply {
        putString(SETTINGS_KEY, WIRELESS_TOGGLE)
    })
}

@Composable
internal fun WirelessAccess(state: ControlState, controller: ImsController, canConnect: Boolean, offline: Boolean) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var unavailable by remember { mutableStateOf(false) }
    var disabling by remember { mutableStateOf(false) }
    fun openDeveloperSettings() {
        unavailable = !context.openSettings(developerSettings(), Intent(Settings.ACTION_SETTINGS))
    }
    Surface(color = colors.surfaceContainer, shape = RoundedCornerShape(24.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    when {
                        state.connected -> localized(R.string.pair_phone_connected, "Телефон подключён")
                        state.busy -> localized(R.string.wireless_connecting, "Подключение…")
                        state.searching -> localized(R.string.wireless_pairing_code, "Код сопряжения")
                        offline -> localized(R.string.wireless_wi_fi_required, "Нужен Wi-Fi")
                        state.knownPair -> localized(R.string.wireless_sim_settings_access, "Доступ к настройкам SIM")
                        else -> localized(R.string.wireless_wireless_debugging, "Беспроводная отладка")
                    },
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = type.titleLarge,
                )
                HelpButton(localized(R.string.wireless_wireless_debugging, "Беспроводная отладка"), ACCESS_HELP + localized(R.string.wireless_n_nto_unlock_developer_options_tap, "\n\nЧтобы открыть меню разработчика, нажмите семь раз на номер сборки в разделе «О телефоне»."))
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (offline && !state.busy && !state.searching) Text(localized(R.string.offline_read_only, "Для изменений нужен Wi-Fi"), style = type.bodyMedium)
            else if (!offline && state.busy && !state.connected && state.preview != null)
                Text(androidx.compose.ui.res.stringResource(R.string.checking_sim_settings), style = type.bodyMedium)
            else state.message?.takeIf { it.isNotBlank() }?.let { Text(it, style = type.bodyMedium) }
            if (state.connected && !state.busy) {
                OutlinedButton(onClick = { controller.disconnect() }, enabled = !state.busy) {
                    Text(localized(R.string.wireless_disconnect, "Отключиться"))
                }
            } else if (!state.connected && !state.busy && (canConnect || state.searching)) {
                if (offline && !state.searching) {
                    Button(onClick = { unavailable = !context.openSettings(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(localized(R.string.wireless_wi_fi_settings, "Настройки Wi-Fi")) }
                } else PairingSetup(state, controller, ::openDeveloperSettings, onDisable = { disabling = true })
            }
            if (!state.busy && state.autoCount > 0) {
                if (offline || !canConnect || !state.knownPair || state.connected || state.searching) {
                    TextButton(onClick = { disabling = true }) {
                        Text(localized(R.string.wireless_disable_automatic_restore_for_all_sims, "Отключить автоприменение для всех SIM"), color = colors.onSurfaceVariant)
                    }
                }
                if (disabling) DisableRestoreDialog(controller) { disabling = false }
            }
            if (unavailable) {
                Text(localized(R.string.wireless_open_developer_options_manually_in_phone, "Откройте раздел «Для разработчиков» в настройках телефона вручную."), style = type.bodyMedium)
            }
        }
    }
}

@Composable
private fun PairingSetup(state: ControlState, controller: ImsController, openSettings: () -> Unit, onDisable: () -> Unit) {
    val activity = LocalActivity.current as? MainActivity
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    var alternatives by remember(state.searching) { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var portInput by remember { mutableStateOf("") }
    val start = {
        controller.startDiscovery()
        if (activity != null) activity.preparePairingNotification() else openSettings()
    }
    if (!state.searching) {
        if (state.knownPair) {
            if (state.message == null && !state.pairAgain && !state.offerPairing) Text(localized(R.string.wireless_pairing_saved_no_new_code_needed, "Сопряжение сохранено. Повторный код не нужен."), style = type.bodyMedium)
        } else {
            Text(localized(R.string.wireless_1_connect_to_trusted_wi_fi, "1. Подключитесь к доверенной сети Wi-Fi и включите беспроводную отладку."))
            Text(localized(R.string.wireless_2_select_pairing_by_code, "2. Выберите сопряжение по коду."))
            Text(localized(R.string.wireless_3_enter_six_digits_in_the, "3. Введите шесть цифр в уведомлении signal-ims."))
            Text(localized(R.string.wireless_debugging_grants_advanced_access_to_your, "Отладка даёт расширенный доступ к телефону."), style = type.bodySmall,
                color = colors.onSurfaceVariant)
        }
        Button(onClick = { if (state.knownPair && !state.pairAgain) controller.connect() else start() },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text(when {
                state.pairAgain -> localized(R.string.wireless_pair_again_with_code, "Сопрячь заново по коду")
                state.knownPair -> localized(R.string.wireless_connect, "Подключиться")
                else -> localized(R.string.wireless_open_debugging_settings, "Открыть настройки отладки")
            })
        }
        if (state.knownPair && state.offerPairing && state.pairAgain) {
            OutlinedButton(onClick = { controller.connect() }, modifier = Modifier.fillMaxWidth()) {
                Text(localized(R.string.wireless_connect, "Подключиться"))
            }
        }
        if (state.knownPair && state.offerPairing && !state.pairAgain) {
            OutlinedButton(onClick = start, modifier = Modifier.fillMaxWidth()) {
                Text(localized(R.string.wireless_pair_again_with_code, "Сопрячь заново по коду"))
            }
        }
    } else if (!state.busy) {
        Text(if (state.pairingPort == null) localized(R.string.wireless_waiting_for_android_code, "Ожидаем код Android")
            else localized(R.string.wireless_phone_found_enter_code_in_notification, "Телефон найден · введите код в уведомлении"), style = type.titleMedium)
        Text(localized(R.string.wireless_keep_the_pairing_dialog_open_swipe, "Оставьте окно сопряжения открытым. Смахните вниз и выберите «Ввести код»."),
            style = type.bodyMedium)
        Button(onClick = start, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text(localized(R.string.wireless_back_to_settings, "Вернуться в настройки"))
        }
        TextButton(onClick = { controller.stopDiscovery() }) { Text(localized(R.string.wireless_stop_searching, "Отменить поиск")) }
    }
    if (!state.busy) {
        if (state.knownPair && !state.searching) {
            TextButton(onClick = { alternatives = true }, modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.wireless_connection_settings, "Настройки подключения")) }
            if (alternatives) AlertDialog(
                onDismissRequest = { alternatives = false },
                title = { Text(localized(R.string.wireless_connection_settings, "Настройки подключения")) },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(onClick = { alternatives = false; openSettings() }) { Text(localized(R.string.wireless_open_debugging_settings, "Открыть настройки отладки")) }
                    TextButton(onClick = { alternatives = false; start() }) { Text(localized(R.string.wireless_pair_again_with_code, "Сопрячь заново по коду")) }
                    TextButton(onClick = { alternatives = false; manual = true }) { Text(localized(R.string.wireless_enter_code_or_port, "Ввести код или порт")) }
                    if (state.autoCount > 0) TextButton(onClick = { alternatives = false; onDisable() }) {
                        Text(localized(R.string.wireless_disable_automatic_restore_for_all_sims, "Отключить автоприменение для всех SIM"))
                    }
                } },
                confirmButton = { TextButton(onClick = { alternatives = false }) { Text(localized(R.string.editor_close, "Закрыть")) } },
            )
        } else TextButton(onClick = { manual = true }) { Text(localized(R.string.wireless_enter_code_manually, "Ввести код вручную")) }
        if (manual) AlertDialog(
            onDismissRequest = { manual = false },
            title = { Text(localized(R.string.wireless_manual_connection, "Ручное подключение")) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            if (!state.searching) {
                OutlinedTextField(
                    value = portInput, onValueChange = { input ->
                        input.asciiDigits(5)?.let { portInput = it }
                    },
                    label = { Text(localized(R.string.wireless_connection_port, "Порт подключения")) },
                    supportingText = { Text(localized(R.string.wireless_optional_shown_on_the_main_debugging, "Необязательно. Указан на главной странице отладки, вне окна кода.")) },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = { controller.connect(portInput.toIntOrNull()) },
                    enabled = portInput.isEmpty() || (portInput.toIntOrNull() ?: 0) in 1..65535,
                    modifier = Modifier.fillMaxWidth()) { Text(localized(R.string.wireless_connect_without_code, "Подключиться без кода")) }
            }
            PairingCode(state, controller)
            } },
            confirmButton = { TextButton(onClick = { manual = false }) { Text(localized(R.string.editor_close, "Закрыть")) } },
        )
    }
}

@Composable
private fun PairingCode(state: ControlState, controller: ImsController) {
    // The short-lived code never belongs in saved instance state or a view model.
    var code by remember(state.busy) { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    val portNumber = port.toIntOrNull()
    val badPort = port.isNotEmpty() && (portNumber == null || portNumber !in 1..65535)
    val pairingPort = state.pairingPort
    Text(
        localized(R.string.wireless_in_split_screen_enter_the_code, "Для разделённого экрана введите код здесь. При необходимости укажите порт под кодом."),
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        when {
            pairingPort != null -> localized(R.string.wireless_pairing_port_found_1, "Найден порт сопряжения $pairingPort", pairingPort)
            state.searching -> localized(R.string.wireless_finding_pairing_port, "Ищем порт сопряжения…")
            else -> localized(R.string.wireless_if_search_fails_enter_the_port, "Если поиск не сработал, укажите порт вручную.")
        },
        style = MaterialTheme.typography.labelLarge,
    )
    OutlinedTextField(
        value = code,
        onValueChange = { input ->
            input.asciiDigits(6)?.let { code = it }
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(localized(R.string.wireless_pairing_code, "Код сопряжения")) },
        singleLine = true,
        enabled = !state.busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        visualTransformation = PasswordVisualTransformation(),
    )
    OutlinedTextField(
        value = port,
        onValueChange = { input ->
            input.asciiDigits(5)?.let { port = it }
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(localized(R.string.wireless_manual_port, "Порт вручную")) },
        placeholder = { Text(localized(R.string.wireless_automatic_search, "Автопоиск")) },
        singleLine = true,
        enabled = !state.busy,
        isError = badPort,
        supportingText = {
            Text(if (badPort) localized(R.string.wireless_enter_a_port_from_1_to, "Введите порт от 1 до 65535") else localized(R.string.wireless_optional_automatic_search_is_on_by, "Необязательно, по умолчанию работает автопоиск"))
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    Button(
        onClick = {
            if (code.length == 6 && !badPort && !controller.state.value.busy) {
                val input = code
                code = ""
                port = ""
                controller.pair(input, portNumber)
            }
        },
        enabled = code.length == 6 && !badPort && !state.busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(localized(R.string.wireless_pair_and_connect, "Создать пару и подключиться")) }
}

@Composable
internal fun DisableRestoreDialog(controller: ImsController, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = { dismiss() },
        title = { Text(localized(R.string.restore_disable_automatic_restore, "Отключить восстановление?")) },
        text = { Text(localized(R.string.wireless_the_app_will_no_longer_apply, "После перезагрузки signal-ims больше не будет применять настройки. Действующие настройки останутся без изменений.")) },
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                controller.disableAllAutoRestore()
            }) { Text(localized(R.string.restore_disable, "Отключить")) }
        },
        dismissButton = { TextButton(onClick = { dismiss() }) { Text(localized(R.string.restore_cancel, "Отмена")) } },
    )
}
