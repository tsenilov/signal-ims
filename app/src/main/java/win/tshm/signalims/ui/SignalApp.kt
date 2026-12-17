package win.tshm.signalims.ui

import win.tshm.signalims.localized
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import win.tshm.signalims.R
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import win.tshm.signalims.control.ImsController

@Composable
fun SignalApp() {
    val context = LocalContext.current
    val controller = viewModel<ImsController>()
    var lastRefresh by rememberSaveable { mutableLongStateOf(-10_000L) }
    val refresh: (Boolean) -> Unit = { manual ->
        val now = SystemClock.elapsedRealtime()
        val state = controller.state.value
        if (state.connected && !state.busy && (manual || now - lastRefresh >= 10_000L)) {
            lastRefresh = now
            controller.refresh()
        }
    }
    val scheme = if (isSystemInDarkTheme()) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }
    MaterialTheme(colorScheme = scheme) {
        var demo by rememberSaveable { mutableStateOf(false) }
        var simsRequested by rememberSaveable {
            mutableStateOf(context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        Surface(modifier = Modifier.fillMaxSize(), color = scheme.surface) {
            Box(
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.TopCenter,
            ) {
                val page = Modifier.widthIn(max = 640.dp).fillMaxSize()
                if (demo) {
                    DemoScreen(page, onExit = { demo = false })
                } else {
                    HomeScreen(
                        modifier = page,
                        controller = controller,
                        onRefresh = refresh,
                        simsRequested = simsRequested,
                        onRequestFinished = { simsRequested = true },
                        onDemo = { demo = true },
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier,
    controller: ImsController,
    onRefresh: (manual: Boolean) -> Unit,
    simsRequested: Boolean,
    onRequestFinished: () -> Unit,
    onDemo: () -> Unit,
) {
    val context = LocalContext.current
    var about by rememberSaveable { mutableStateOf(false) }
    var settingsUnavailable by rememberSaveable { mutableStateOf(false) }
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrandMark(28.dp)
            Text("signal-ims", modifier = Modifier.weight(1f).padding(start = 10.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            IconButton(onClick = { about = true }) {
                Icon(Icons.Rounded.Info, localized(R.string.update_about, "О приложении"))
            }
        }
        MySims(
            controller = controller,
            onRefresh = onRefresh,
            requested = simsRequested,
            onRequestFinished = onRequestFinished,
            onPermissionSettings = {
                settingsUnavailable = !context.openSettings(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    Intent(Settings.ACTION_APPLICATION_SETTINGS),
                )
            },
            onNetwork = { subId ->
                val selected = Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
                if (subId != null) selected.putExtra(Settings.EXTRA_SUB_ID, subId)
                settingsUnavailable = !context.openSettings(
                    selected, Intent(Settings.ACTION_WIRELESS_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS))
            }
        )
    }
    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("signal-ims · " + win.tshm.signalims.BuildConfig.VERSION_NAME) },
            text = {
                Text(
                    localized(R.string.about_volte_uses_4g_for_calls_vowifi, "VoLTE позволяет звонить в сети 4G, VoWiFi — по Wi-Fi. ") +
                        localized(R.string.about_calls_require_ims_registration_and_carrier, "Для звонков нужна регистрация в IMS и поддержка оператора.\n\n") +
                        localized(R.string.about_unlocking_changes_the_selected_android_settings, "Разблокировка меняет выбранные параметры профиля Android. Чтобы отменить изменения, выберите «Вернуть настройки оператора» до удаления приложения. ") +
                        localized(R.string.about_a_switch_alone_does_not_confirm, "Положение переключателя само по себе не подтверждает регистрацию в сети.\n\n") +
                        localized(R.string.about_demo_mode_lets_you_try_settings, "В деморежиме можно попробовать настройки на учебных SIM без записи в систему."),
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = { TextButton(onClick = { about = false }) { Text(localized(R.string.editor_close, "Закрыть")) } },
            dismissButton = {
                TextButton(onClick = {
                    about = false
                    onDemo()
                }) { Text(localized(R.string.demo_demo_mode, "Деморежим")) }
            },
        )
    }
    if (settingsUnavailable) {
        AlertDialog(
            onDismissRequest = { settingsUnavailable = false },
            title = { Text(localized(R.string.about_cannot_open_settings, "Не удалось открыть настройки")) },
            text = {
                Text(
                    localized(R.string.about_open_phone_settings_manually_names_vary, "Откройте настройки телефона вручную. Названия разделов зависят от версии Android."),
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { settingsUnavailable = false }) { Text(localized(R.string.editor_close, "Закрыть")) }
            },
        )
    }
}

internal fun Context.openSettings(vararg options: Intent): Boolean = options.any { intent ->
    try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

@Composable
internal fun BrandMark(size: androidx.compose.ui.unit.Dp) {
    Box(Modifier.size(size).clip(CircleShape), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.ic_signal_background), null, Modifier.fillMaxSize())
        Image(painterResource(R.drawable.ic_signal_foreground), null, Modifier.fillMaxSize().scale(1.43f))
    }
}

@Composable
internal fun SignalIllustration() {
    val palette = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().height(126.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val u = minOf(size.width / 300f, size.height / 126f)
            for (index in 0..2) {
                val w = (146 + 50 * index) * u
                val h = (52 + 20 * index) * u
                rotate(-12f) {
                    drawOval(palette.onPrimaryContainer.copy(alpha = .31f - .085f * index),
                        center - Offset(w / 2, h / 2), Size(w, h), style = Stroke(width = 1.8f * u))
                }
            }
            drawCircle(palette.primary, 6 * u, center + Offset(88f, -44f) * u)
            drawCircle(palette.tertiary, 5 * u, center + Offset(-105f, 9f) * u)
            drawCircle(palette.tertiary, 3 * u, center + Offset(72f, 12f) * u)
        }
        BrandMark(94.dp)
    }
}
