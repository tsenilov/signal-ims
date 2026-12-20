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
        assertNull(directoryDefault(identifyOperator("Beeline", "250", "ru")))
        assertNull(directoryDefault(null))
        for (entry in carrierEntries.filter { it.country == "RU" }) {
            assertEquals(entry, directoryDefault(identifyOperator(entry.brand, "250", null)))
        }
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
            for (url in listOfNotNull(entry.url, entry.extra5g)) {
                val uri = URI(url)
                assertEquals("https", uri.scheme)
                assertNotNull(uri.host)
                assertNull(uri.userInfo)
                assertNull(uri.query)
            }
        }
    }
}
