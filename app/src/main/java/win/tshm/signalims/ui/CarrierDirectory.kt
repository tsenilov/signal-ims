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

internal enum class Offer(@StringRes val title: Int) {
    LISTED(R.string.offer_available), EXCLUDED(R.string.offer_excluded), UNKNOWN(R.string.offer_unknown)
}

internal data class CarrierEntry(
    val country: String,
    val brand: String,
    @StringRes val note: Int? = null,
    val url: String? = null,
    val topic: String = "VoWiFi",
    val extra5g: String? = null,
    val lte: Offer = Offer.UNKNOWN,
    val wifi: Offer = Offer.UNKNOWN,
    val nr: Offer = Offer.UNKNOWN,
    val lteSource: String? = null,
) {
    fun groupedOffers() = listOf("VoLTE" to lte, "VoWiFi" to wifi, "VoNR" to nr)
        .groupBy({ it.second }, { it.first }).toSortedMap()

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
private val documented = listOf(
    CarrierEntry("RU", "MegaFon", R.string.directory_mega,
        "https://shop.megafon.ru/connect/tariffs/507406", "VoLTE / VoWiFi", lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "MTS", R.string.directory_mts,
        "https://spb.mts.ru/personal/tehnologii/vowifi",
        lte = Offer.LISTED, wifi = Offer.LISTED,
        lteSource = "https://support.mts.ru/mts_mobilnyy_internet/nastroiki-mobilnogo-interneta/kak-vklyuchit-volte",
        extra5g = "https://support.mts.ru/mts_mobilnyy_internet/nastroiki-mobilnogo-interneta/kak-podklyuchitsya-k-5g"),
    CarrierEntry("RU", "t2", R.string.directory_t2,
        "https://tver.t2.ru/help/article/vowifi-technology", lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "Beeline", url = "https://kola.beeline.ru/customers/products/vowifi/",
        lteSource = "https://kola.beeline.ru/customers/products/volte/", lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "Rostelecom", R.string.offer_moscow, "https://www.company.rt.ru/press/news/d475233/",
        "VoLTE / VoWiFi", lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "Yota", url = "https://www.yota.ru/support/mobile/volte", topic = "VoLTE", lte = Offer.LISTED),
    CarrierEntry("RU", "Motiv", url = "https://volte.motivtelecom.ru/", topic = "VoLTE", lte = Offer.LISTED),
    CarrierEntry("RU", "Bezlimit", url = "https://bezlimit.ru/services", topic = "VoLTE / VoWiFi",
        lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "Allo Incognito", R.string.offer_beeline,
        "https://www.alloincognito.ru/services-all-basic-intellectual/base/volte_vowifi", "VoLTE / VoWiFi",
        lte = Offer.LISTED, wifi = Offer.LISTED),
    CarrierEntry("RU", "Ekomobile", R.string.offer_beeline, "https://ekomobile.ru/uslugi/", wifi = Offer.LISTED),
    CarrierEntry("RU", "SberMobile", R.string.offer_abroad,
        "https://sbermobile.ru/faq/roaming/kakie-est-ogranicheniya-pri-zvonkakh-i-sms-v-rouminge.html", "VoLTE"),
    CarrierEntry("RU", "Yandex", R.string.yandex_note,
        "https://yandex.ru/legal/sim_generalterms/ru/", "§ 5.1.2", lte = Offer.EXCLUDED, wifi = Offer.EXCLUDED),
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

// Silence in public documentation is never an exclusion. Never inherit
// a host network's offers or infer VoNR from the presence of 5G.
internal val carrierEntries = documented + operators.values.distinct()
    .filter { op -> op.logo != null && documented.none { it.country == "RU" && it.brand == op.international } }
    .map { CarrierEntry("RU", it.international) }

@Composable
internal fun OfferSummary(entry: CarrierEntry) {
    entry.groupedOffers().forEach { (status, names) ->
        Text(names.joinToString(" / ") + " · " + stringResource(status.title),
            style = MaterialTheme.typography.bodyMedium,
            color = if (status == Offer.UNKNOWN) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface)
    }
}

// identifyOperator only recognises Russian SIM brands. Never infer a country from the name alone.
internal fun directoryDefault(operator: Operator?) =
    carrierEntries.firstOrNull { it.country == "RU" && it.brand == operator?.international }

@Composable
internal fun CarrierDirectory(sim: SimSummary, details: Boolean = false) {
    val title = stringResource(R.string.directory_title)
    var open by remember(sim.subId, sim.operator) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(if (details) stringResource(R.string.more_ims) else title, Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
    }
    if (!open) return

    val locale = LocalConfiguration.current.locales[0]
    val labels = remember(locale) {
        val collator = java.text.Collator.getInstance(locale)
        carrierEntries.map { it to it.label(locale) }.sortedWith { a, b -> collator.compare(a.second, b.second) }
    }
    var selected by remember { mutableStateOf(directoryDefault(sim.operator)) }
    var menu by remember { mutableStateOf(false) }
    HelpDialog(title, { open = false }) {
        Box {
            OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                Text(selected?.label(locale) ?: stringResource(R.string.directory_select), Modifier.weight(1f))
                Icon(Icons.Default.ArrowDropDown, null)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                labels.forEach { (entry, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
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
                if (entry.country == "RU") OfferSummary(entry)
                entry.note?.let { Text(stringResource(it), Modifier.padding(top = 8.dp)) }
                entry.url?.let { DirectoryLink(entry.topic, it) }
                entry.lteSource?.let { DirectoryLink("VoLTE", it) }
                entry.extra5g?.let { url ->
                    Text(stringResource(R.string.directory_pixel))
                    DirectoryLink("5G", url)
                }
                val date = reviewed.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
                if (entry.url != null) Text(stringResource(R.string.directory_date, date), style = MaterialTheme.typography.bodySmall)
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
