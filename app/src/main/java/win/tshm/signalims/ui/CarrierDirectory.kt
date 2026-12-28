package win.tshm.signalims.ui

import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
internal fun OfferSummary(entry: CarrierEntry, noteShown: Boolean = false) {
    entry.groupedOffers().forEach { (status, names) ->
        // The dated terms already name both excluded services.
        if (entry.note == R.string.yandex_note && status == Offer.EXCLUDED) {
            if (!noteShown) Text(stringResource(R.string.yandex_note), style = MaterialTheme.typography.bodyMedium)
        } else Text(names.joinToString(" / ") + " · " + stringResource(status.title),
            style = MaterialTheme.typography.bodyMedium,
            color = if (status == Offer.UNKNOWN) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface)
    }
}

// identifyOperator only recognises Russian SIM brands. Never infer a country from the name alone.
internal fun directoryDefault(operator: Operator?) =
    carrierEntries.firstOrNull { it.country == "RU" && it.brand == operator?.international }

// Search across localized country names and both spellings of a brand without
// changing SIM identification or conflating brands in different markets.
internal data class DirectoryRow(val entry: CarrierEntry, val label: String, val keywords: List<String>) {
    val country = label.substringBefore(" · ")
    val name = label.substringAfter(" · ")
    val operator = if (entry.country == "RU")
        operators.values.firstOrNull { it.international == entry.brand } else null
}

private fun String.searchKey() = lowercase(Locale.ROOT).replace('ё', 'е')
    .filterNot { it.isWhitespace() || it in ".·‐‑–—-．" }

internal fun directoryRows(locale: Locale): List<DirectoryRow> {
    val collator = java.text.Collator.getInstance(locale)
    val ru = Locale.forLanguageTag("ru")
    return carrierEntries.map { entry ->
        val label = entry.label(locale)
        val aliases = if (entry.country == "RU")
            operators.filterValues { it.international == entry.brand }.keys else emptySet()
        val words = listOf(label, entry.country, entry.label(ru), entry.label(Locale.ENGLISH)) + aliases
        DirectoryRow(entry, label, words.map { it.searchKey() }.distinct())
    }.sortedWith { a, b -> collator.compare(a.label, b.label) }
}

private val querySpaces = Regex("""[\s\p{Z}]+""")

internal fun List<DirectoryRow>.matchingCarriers(query: String): List<DirectoryRow> {
    val terms = query.split(querySpaces).map { it.searchKey() }.filter { it.isNotEmpty() }.distinct()
    if (terms.isEmpty()) return this
    return filter { row -> terms.all { term -> row.keywords.any { term in it } } }
}

@Composable
private fun CarrierPicker(current: CarrierEntry?, dismiss: () -> Unit, choose: (CarrierEntry) -> Unit) {
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        CarrierPickerContent(current, dismiss, choose)
    }
}

@Composable
internal fun CarrierPickerContent(current: CarrierEntry?, dismiss: () -> Unit, choose: (CarrierEntry) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val rows = remember(locale) { directoryRows(locale) }
    var query by remember { mutableStateOf("") }
    val groups = remember(rows, query, current) {
        rows.matchingCarriers(query)
            .sortedBy { when {
                it.entry == current -> 0
                it.entry.country == current?.country -> 1
                else -> 2
            } }
            .groupBy { it.country }
    }
    val title = stringResource(R.string.directory_title)
    Surface(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 8.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = dismiss) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.demo_back))
                }
                OutlinedTextField(query, { query = it.take(96) }, singleLine = true,
                    modifier = Modifier.weight(1f).testTag("carrierSearch"),
                    label = { Text(stringResource(R.string.directory_search)) },
                    trailingIcon = if (query.isEmpty()) null else ({
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.directory_clear))
                        }
                    }))
            }
            if (groups.isEmpty()) Text(stringResource(R.string.directory_no_match),
                Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite })
            key(query) {
                LazyColumn(Modifier.fillMaxWidth()) {
                    groups.forEach { (country, matches) ->
                        item(key = "country:$country") {
                            Text(country, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).semantics { heading() },
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        items(matches, key = { it.label }) { row ->
                            val chosen = row.entry == current
                            Surface(shape = MaterialTheme.shapes.large,
                                color = if (chosen) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surface) {
                                Row(Modifier.fillMaxWidth().testTag("brand-" + row.entry.country + "-" + row.entry.brand)
                                    .clickable(role = Role.Button) { choose(row.entry) }
                                    .semantics { selected = chosen }.heightIn(min = 56.dp)
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    row.operator?.let {
                                        OperatorMark(it, row.name, compact = true)
                                        Spacer(Modifier.width(14.dp))
                                    }
                                    Text(row.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                    if (chosen) Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CarrierDirectory(sim: SimSummary, details: Boolean = false) {
    val title = stringResource(R.string.directory_title)
    var open by remember(sim.subId, sim.operator) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag("carrierDirectory")) {
        Text(if (details) stringResource(R.string.more_ims) else title, Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
    }
    if (!open) return

    val locale = LocalConfiguration.current.locales[0]
    var selected by remember { mutableStateOf(directoryDefault(sim.operator)) }
    var picking by remember { mutableStateOf(selected == null) }
    if (picking) {
        CarrierPicker(selected, dismiss = { if (selected == null) open = false else picking = false }) {
            selected = it
            picking = false
        }
        return
    }
    HelpDialog(title, { open = false }) {
        OutlinedButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth()) {
            Text(selected?.label(locale) ?: stringResource(R.string.directory_select), Modifier.weight(1f))
            Icon(Icons.Default.ArrowDropDown, null)
        }
        Text(stringResource(R.string.directory_scope), Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        selected?.let { entry ->
            key(entry) {
                if (entry.country == "RU") OfferSummary(entry)
                entry.note?.takeUnless { it == R.string.yandex_note }?.let { Text(stringResource(it), Modifier.padding(top = 8.dp)) }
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
internal fun YandexTerms() {
    val entry = carrierEntries.single { it.note == R.string.yandex_note }
    DirectoryLink(entry.topic, requireNotNull(entry.url), stringResource(R.string.yandex_terms))
}

@Composable
private fun DirectoryLink(topic: String, url: String, label: String? = null) {
    val context = LocalContext.current
    val uri = remember(url) { Uri.parse(url) }
    var failed by remember(url) { mutableStateOf(false) }
    TextButton(onClick = { failed = !context.openSettings(Intent(Intent.ACTION_VIEW, uri)) },
        modifier = if (label == null) Modifier else Modifier.testTag("yandexTerms")) {
        Text((label ?: "$topic · ${uri.host}") + " ↗")
    }
    if (failed) androidx.compose.foundation.text.selection.SelectionContainer { Text(url) }
}
