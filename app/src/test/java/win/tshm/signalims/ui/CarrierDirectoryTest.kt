package win.tshm.signalims.ui

import java.net.URI
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.R

class CarrierDirectoryTest {
    @Test fun onlyKnownDomesticBrandsArePreselected() {
        assertNull(directoryDefault(identifyOperator("Tele2", null, "kz")))
        assertNull(directoryDefault(identifyOperator("MTS", "257", "ru")))
        assertEquals("RU", directoryDefault(identifyOperator("Beeline", "250", "ru"))?.country)
        assertNull(directoryDefault(null))
        for (entry in carrierEntries.filter { it.country == "RU" }) {
            assertEquals(entry, directoryDefault(identifyOperator(entry.brand, "250", null)))
        }
    }

    @Test fun searchKeepsMarketsSeparateAcrossScriptsAndAliases() {
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ru"), Locale.forLanguageTag("ar"))) {
            val rows = directoryRows(locale)
            fun find(query: String) = rows.matchingCarriers(query).map { it.entry }
            assertEquals(38, find("  ").size)
            assertEquals(carrierEntries.toSet(), find("").toSet())
            for (query in listOf("Мега фон", "megafon", "Mega‑Fon", "мегафонрус"))
                assertEquals("MegaFon", find(query).single().brand)
            for (query in listOf("Яндекс.Сим", "Yandex.SIM", "Яндекс · Сим", "Яндекс．Сим", "Сим\u00a0Яндекс"))
                assertEquals("Yandex", find(query).single().brand)
            assertEquals("MTS", find("мтс").single().brand)
            assertEquals(find("ёта"), find("Ета"))
            assertTrue(find("Ета").any { it.brand == "Yota" })
            assertEquals("t2", find("теле2").single().brand)
            assertEquals(setOf("KZ", "LV", "RU"), find("Tele2").map { it.country }.toSet())
            assertEquals("KZ", find("tele2   Казахстан").single().country)
            assertEquals("UZ", find("UZ Beeline").single().country)
            assertTrue(find("unknown carrier").isEmpty())
        }
    }

    @Test fun allLogoBrandsHaveExplicitEvidenceOrUnknowns() {
        val russian = carrierEntries.filter { it.country == "RU" }
        assertEquals(30, russian.size)
        assertEquals(operators.values.filter { it.logo != null }.map { it.international }.toSet(),
            russian.map { it.brand }.toSet())
        for (entry in russian) {
            val groups = entry.groupedOffers()
            assertEquals(3, groups.values.flatten().distinct().size)
            assertEquals(Offer.UNKNOWN, entry.nr)
            if (groups.keys.any { it != Offer.UNKNOWN }) assertNotNull(entry.url)
            if (entry.brand != "Yandex") assertFalse(groups.containsKey(Offer.EXCLUDED))
        }
        fun get(brand: String) = russian.single { it.brand == brand }
        assertEquals(Offer.EXCLUDED, get("Yandex").wifi)
        assertEquals(Offer.EXCLUDED, get("Yandex").lte)
        assertEquals(Offer.LISTED, get("MegaFon").wifi)
        assertEquals(Offer.LISTED, get("Yota").lte)
        assertEquals(Offer.UNKNOWN, get("Yota").wifi)
        assertEquals(Offer.UNKNOWN, get("SberMobile").lte)
    }

    @Test fun yandexRestrictionsDoNotApplyToMegaFon() {
        val yandex = directoryDefault(identifyOperator("Яндекс Сим", "250", null))!!
        val mega = directoryDefault(identifyOperator("MegaFon VoWiFi", "250", null))!!
        assertEquals(R.string.yandex_note, yandex.note)
        assertEquals(R.string.directory_mega, mega.note)
        assertEquals("yandex.ru", URI(yandex.url).host)
        assertTrue(URI(mega.url).host.endsWith(".megafon.ru"))
        assertEquals(listOf(yandex), carrierEntries.filter { it.note == R.string.yandex_note })
    }

    @Test fun labelsDistinguishMarketsAndSourcesUseFixedHttpsLinks() {
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ru"), Locale.forLanguageTag("ar"))) {
            assertEquals(carrierEntries.size, carrierEntries.map { it.label(locale) }.distinct().size)
        }
        assertEquals(setOf("KZ", "LV"), carrierEntries.filter { it.brand == "Tele2" }.map { it.country }.toSet())
        for (entry in carrierEntries) {
            for (url in listOfNotNull(entry.url, entry.extra5g, entry.lteSource)) {
                val uri = URI(url)
                assertEquals("https", uri.scheme)
                assertNotNull(uri.host)
                assertNull(uri.userInfo)
                assertNull(uri.query)
            }
        }
    }
}
