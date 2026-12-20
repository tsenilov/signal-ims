package win.tshm.signalims.ui

import win.tshm.signalims.asciiDigits
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class TranslationsTest {
    private val res = File("src/main/res")
    private val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()

    private fun strings(dir: String): Map<String, String> {
        return File(res, "values").listFiles().orEmpty().filter {
            it.extension == "xml" && it.name != "app.xml" && xml.parse(it).getElementsByTagName("string").length > 0
        }.map { it.name }.sorted().flatMap { file ->
            val nodes = xml.parse(File(res, "$dir/$file")).getElementsByTagName("string")
            (0 until nodes.length).map { i ->
                val item = nodes.item(i) as Element
                item.getAttribute("name") to item.textContent.trim('"')
            }
        }.toMap()
    }

    @Test fun decimalKeyboardsRetainLeadingZerosAndRejectNonDigits() {
        for (input in listOf("012345", "٠١٢٣٤٥", "۰۱۲۳۴۵", "০১২৩৪৫", "०१२३४५", "０１２３４５")) {
            assertEquals("012345", input.asciiDigits(6))
            assertNull(input.asciiDigits(5))
        }
        assertEquals("65535", "٦٥٥٣٥".asciiDigits(5))
        assertEquals("", "".asciiDigits(6))
        for (input in listOf("12345A", "1234.5", "-12345", "¹23456", "12345\u202e")) {
            assertNull(input.asciiDigits(6))
        }
    }

    @Test fun simTerminologyAndRoamingWarnings() {
        for (locale in listOf("kk", "ar")) {
            for ((key, text) in strings("values-$locale")) {
                assertFalse("$locale/$key", text.contains("симфон", ignoreCase = true) || text.contains("السمعة"))
            }
        }
        for (dir in res.listFiles().orEmpty().filter { it.name.startsWith("values") && File(it, "strings.xml").exists() }) {
            val messages = strings(dir.name)
            for (key in listOf("editor_your_phone_will_reconnect_the_calling",
                "change_profile_rejected_check_the_active_sim", "change_some_settings_are_unconfirmed_refresh_sim")) {
                val text = messages.getValue(key)
                assertTrue("${dir.name}/$key", listOf("SIM", "सिम", "সিম", "سم").any { it in text })
            }
            assertTrue(dir.name, "VoWiFi" in messages.getValue("help_allow_wi_fi_calling_by_default"))
        }
    }

    @Test fun allDeclaredLanguagesHaveEveryStringAndSameArguments() {
        val config = xml.parse(File(res, "xml/locales_config.xml")).getElementsByTagName("locale")
        val english = strings("values")
        assertTrue(english.size >= 400)
        val placeholder = Regex("""%[0-9]+[$]s|%%""")
        fun arguments(value: String) = placeholder.findAll(value).map { it.value }.sorted().toList()
        assertEquals(13, config.length)
        for (i in 0 until config.length) {
            val language = (config.item(i) as Element).getAttribute("android:name")
            val dir = when (language) {
                "en" -> "values"
                "id" -> "values-in"
                "zh-Hans" -> "values-zh"
                else -> "values-$language"
            }
            val local = strings(dir)
            assertEquals(language, english.keys, local.keys)
            for ((key, text) in local) {
                val id = "$language/$key"
                assertTrue(id, text.isNotBlank())
                assertFalse(id, text.any { it == '⁇' || it == '�' })
                assertEquals(id, arguments(english.getValue(key)), arguments(text))
            }
        }
    }
}
