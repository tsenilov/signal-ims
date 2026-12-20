package win.tshm.signalims.ui

import androidx.annotation.DrawableRes
import java.util.Locale
import win.tshm.signalims.R

internal data class Operator(
    val russian: String,
    val international: String,
    @DrawableRes val logo: Int?,
    val inset: Boolean,
)

private val separators = Regex("[^a-zа-яё0-9]")
private val voiceSuffix = Regex("""(?:vowifi|volte|wificalling|звонкипоwifi)+$""")
private fun String.key() = lowercase(Locale.ROOT).replace(separators, "")

// Match the SIM brand, never a visited network or an MVNO’s host MNC.
internal fun identifyOperator(carrier: String, mcc: String?, country: String?): Operator? {
    val russianSim = if (mcc.isNullOrBlank()) country.equals("ru", true) else mcc == "250"
    if (!russianSim) return null
    return operators[carrier.key().replace(voiceSuffix, "")]
}

internal val operators = buildMap<String, Operator> {
    fun add(ru: String, en: String, logo: Int?, inset: Boolean = false, aliases: List<String> = emptyList()) {
        val operator = Operator(ru, en, logo, inset)
        for (name in aliases + ru + en) {
            val previous = put(name.key(), operator)
            check(previous == null || previous == operator) { "Ambiguous carrier alias" }
        }
    }
    add("Яндекс", "Yandex", R.drawable.carrier_yandex,
        aliases = listOf("Яндекс Сим", "Yandex SIM", "Яндекс Мобайл", "Yandex Mobile", "Яндекс Связь", "Yandex RU"))
    add("МегаФон", "MegaFon", R.drawable.carrier_megafon, aliases = listOf("megafon", "megafonrus", "rusmegafon", "megafonru", "мегафонрус", "megafonrussia"))
    add("МТС", "MTS", R.drawable.carrier_mts, aliases = listOf("mtsrus", "rusmts", "mtsru", "mtsrussia", "мтсрус"))
    add("билайн", "Beeline", R.drawable.carrier_beeline, aliases = listOf("beelineru", "beelinerus", "rusbeeline", "beelinerussia", "bee line gsm", "билайнрус", "vimpelcom"))
    add("Т2", "t2", R.drawable.carrier_t2, aliases = listOf("tele2", "tele2ru", "tele2rus", "теле2", "tele2russia", "t2ru", "t2rus", "руст2"))
    add("Йота", "Yota", R.drawable.carrier_yota, aliases = listOf("yotaru", "yotarus", "ёта"))
    add("Ростелеком", "Rostelecom", R.drawable.carrier_rostelecom, aliases = listOf("rtmobile", "rtkmobile", "rtk", "ртмобайл", "ростелекоммобайл"))
    add("Т-Мобайл", "T-Mobile RU", R.drawable.carrier_tmobile, aliases = listOf("tinkoff", "tinkoffmobile", "тинькоффмобайл", "тинькофф", "tmobile", "tbankmobile", "tmob", "тмоб", "tmobilerus", "тбанкмобайл", "tbankmob", "тмобайлру"))
    add("СберМобайл", "SberMobile", R.drawable.carrier_sber, aliases = listOf("сбермобил", "sber", "sberbankmobile", "поговорим"))
    add("ВТБ Мобайл", "VTB Mobile", R.drawable.carrier_vtb, aliases = listOf("vtb", "втб", "vtbmob", "втбмобил"))
    add("Газпромбанк Мобайл", "Gazprombank Mobile", R.drawable.carrier_gpb, inset = true, aliases = listOf("gpbmobile", "gpbmob", "гпбмобайл", "gpb", "гпб", "gazprommobile"))
    add("Летай", "Letai", R.drawable.carrier_letai, aliases = listOf("tattelecom", "tattel", "таттелеком", "letay", "летаймобайл"))
    add("Миранда", "Miranda", R.drawable.carrier_miranda, inset = true, aliases = listOf("mirandamedia", "мирандамедиа", "mirandamobile", "mirandaru"))
    add("+7Телеком", "+7Telecom", R.drawable.carrier_seven, inset = true, aliases = listOf("7telekom", "плюс7телеком"))
    add("Крымтелеком", "Krymtelecom", R.drawable.carrier_krymtelecom, inset = true, aliases = listOf("crimeatelecom", "krymtelekom", "ktkru"))
    add("Волна", "Volna", R.drawable.carrier_volna, inset = true, aliases = listOf("volnamobile", "волнамобайл", "volnamob"))
    add("Вин Мобайл", "Win mobile", R.drawable.carrier_win, inset = true, aliases = listOf("win", "к-телеком", "ktelecom", "winrus"))
    add("МСН Телеком", "MCN Telecom", R.drawable.carrier_mcn, inset = true, aliases = listOf("mc n", "mcnmobile", "мсн", "мснтелеком"))
    add("МТТ", "MTT", R.drawable.carrier_mtt, aliases = listOf("mttmobile", "мттмобайл"))
    add("Телетай", "Teletie", R.drawable.carrier_teletie, inset = true, aliases = listOf("teletay"))
    add("Экомобайл", "Ekomobile", R.drawable.carrier_ekomobile, aliases = listOf("ecomobile"))
    add("Некст Мобайл", "Next Mobile", R.drawable.carrier_next, aliases = listOf("next", "некст"))
    add("Безлимит", "Bezlimit", R.drawable.carrier_unlim, inset = true, aliases = listOf("безлимитмобайл"))
    add("МОТИВ", "Motiv", R.drawable.carrier_motiv, aliases = listOf("motivru", "motivtelecom", "motivgsm", "мотивтелеком"))
    add("МГТС", "MGTS", null, aliases = listOf("mgtsmobile", "мгтсмобайл"))
    add("Альфа-Мобайл", "Alfa Mobile", null, aliases = listOf("alfamob", "alfabankmobile"))
    add("ПСБ Мобайл", "PSB Mobile", null, aliases = listOf("psb", "псб", "psbmobile"))
    add("Халва Мобайл", "Halva Mobile", null, aliases = listOf("halvamob", "совкомбанкмобайл"))
    add("ТТК Мобайл", "TTK Mobile", R.drawable.carrier_ttk, aliases = listOf("ttk", "ттк"))
    add("Скай Линк", "Skylink", null, aliases = listOf("скайлинк"))
    add("Феникс", "Phoenix", null, aliases = listOf("фениксднр", "phoenixdnr", "feniks", "phoenixru"))
    add("Лугаком", "Lugacom", null, aliases = listOf("lugakom"))
    add("Севмобайл", "Sevmobile", null, aliases = listOf("sevmobayl"))
    add("ВТК Мобайл", "VTK Mobile", null, aliases = listOf("vtk", "втк"))
    add("СМАРТС", "SMARTS", R.drawable.carrier_smarts, inset = true)
    add("Сотел", "Sotel", null, aliases = listOf("сотелссб"))
    add("Дэником", "Danycom", R.drawable.carrier_danycom, aliases = listOf("danycommobile", "даником"))
    add("Матрикс Мобайл", "Matrix Mobile", R.drawable.carrier_matrix, aliases = listOf("matrix", "матрикс"))
    add("Айва Мобайл", "Aiva Mobile", null, aliases = listOf("aiva", "айва"))
    add("Миател", "Miatel", R.drawable.carrier_miatel, inset = true, aliases = listOf("miatelmobile"))
    add("Манго Телеком", "Mango Telecom", null, aliases = listOf("mangooffice", "mangomobile", "мангоофис"))
    add("СИМ-СИМ", "Sim Sim", null, aliases = listOf("simsimmobile"))
    add("Алло Инкогнито", "Allo Incognito", R.drawable.carrier_allo, aliases = listOf("alloincognito"))
    add("ГЛОНАСС", "GLONASS", null, aliases = listOf("эра-глонасс", "eraglonass"))
    add("Вайнах Телеком", "Vainakh Telecom", null, aliases = listOf("vaynakhtelecom"))
    add("Основа Телеком", "Osnova Telecom", null)
}
