package win.tshm.signalims.ui

import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import win.tshm.signalims.R

internal data class CarrierEntry(
    val country: String,
    val brand: String,
    @StringRes val note: Int,
    val url: String,
    val topic: String = "VoWiFi",
    val extra5g: String? = null,
) {
    fun label(locale: Locale): String {
        val name = when {
            country != "RU" -> brand
            brand == "Yandex" -> if (locale.language == "ru") "Яндекс Сим" else "Yandex SIM"
            locale.language == "ru" -> operators.values.first { it.international == brand }.russian
            else -> brand
        }
        return Locale.Builder().setRegion(country).build().getDisplayCountry(locale) + " · " + name
    }
}

// Recheck both the summary and the link before changing this date.
private val reviewed = LocalDate.of(2026, 12, 20)
internal val carrierEntries = listOf(
    CarrierEntry("RU", "MegaFon", R.string.directory_mega,
        "https://shop.megafon.ru/connect/tariffs/507406", "VoLTE / VoWiFi"),
    CarrierEntry("RU", "MTS", R.string.directory_mts,
        "https://spb.mts.ru/personal/tehnologii/vowifi",
        extra5g = "https://support.mts.ru/mts_mobilnyy_internet/nastroiki-mobilnogo-interneta/kak-podklyuchitsya-k-5g"),
    CarrierEntry("RU", "t2", R.string.directory_t2,
        "https://tver.t2.ru/help/article/vowifi-technology"),
    CarrierEntry("RU", "Yandex", R.string.yandex_note,
        "https://yandex.ru/legal/sim_generalterms/ru/", "§ 5.1.2"),
    CarrierEntry("KZ", "Tele2", R.string.directory_kz,
        "https://tele2.kz/new/vowifi"),
    CarrierEntry("KZ", "Kcell", R.string.directory_kcell,
        "https://kcell.kz/faq/5G_kcell/1047", "5G"),
    CarrierEntry("UZ", "Beeline", R.string.directory_uz,
        "https://beeline.uz/ru/events/news/beeline-predstavlyaet-golosovye-vyzovy-cherez-wi-fi"),
    CarrierEntry("AM", "Viva", R.string.directory_am,
        "https://www.viva.am/en/individual-customers/news/detail/2023/12/08/wi-fi-calling"),
    CarrierEntry("UA", "Kyivstar", R.string.directory_ua,
        "https://kyivstar.ua/vowifi"),
    CarrierEntry("MD", "Orange", R.string.directory_md,
        "https://www.orange.md/ro/apelvolte", "VoLTE"),
    CarrierEntry("EE", "Telia", R.string.directory_ee,
        "https://www.telia.ee/era/mobiil/muud-lisateenused/volte-vowifi"),
    CarrierEntry("LV", "Tele2", R.string.directory_lv,
        "https://www.tele2.lv/palidziba/par-pakalpojumiem-un-ligumiem/papildu-pakalpojumi/kam-ir-pieejams-vowifi/"),
)

// identifyOperator only recognises Russian SIM brands. Never infer a country from the name alone.
internal fun directoryDefault(operator: Operator?) =
    carrierEntries.firstOrNull { it.country == "RU" && it.brand == operator?.international }

@Composable
internal fun CarrierDirectory(sim: SimSummary) {
    val title = stringResource(R.string.directory_title)
    var open by remember(sim.subId, sim.operator) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(title, Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
    }
    if (!open) return

    val locale = LocalConfiguration.current.locales[0]
    var selected by remember { mutableStateOf(directoryDefault(sim.operator)) }
    var menu by remember { mutableStateOf(false) }
    HelpDialog(title, { open = false }) {
        Box {
            OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                Text(selected?.label(locale) ?: stringResource(R.string.directory_select), Modifier.weight(1f))
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                carrierEntries.forEach { entry ->
                    DropdownMenuItem(text = { Text(entry.label(locale)) }, onClick = {
                        selected = entry
                        menu = false
                    })
                }
            }
        }
        Text(stringResource(R.string.directory_scope), Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        selected?.let { entry ->
            key(entry) {
                Text(stringResource(entry.note))
                DirectoryLink(entry.topic, entry.url)
                entry.extra5g?.let { url ->
                    Text(stringResource(R.string.directory_pixel))
                    DirectoryLink("5G", url)
                }
                val date = reviewed.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
                Text(stringResource(R.string.directory_date, date), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DirectoryLink(topic: String, url: String) {
    val context = LocalContext.current
    val uri = remember(url) { Uri.parse(url) }
    var failed by remember(url) { mutableStateOf(false) }
    TextButton(onClick = { failed = !context.openSettings(Intent(Intent.ACTION_VIEW, uri)) }) {
        Text("$topic · ${uri.host} ↗")
    }
    if (failed) androidx.compose.foundation.text.selection.SelectionContainer { Text(url) }
}
