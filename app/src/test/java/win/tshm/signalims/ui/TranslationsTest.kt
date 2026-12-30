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
    // App language tags use BCP 47. Android's resource folder for Indonesian uses "in".
    private val languages = mapOf(
        "en" to "values", "ru" to "values-ru", "zh-Hans" to "values-zh",
        "hi" to "values-hi", "es" to "values-es", "ar" to "values-ar",
        "fr" to "values-fr", "bn" to "values-bn", "pt" to "values-pt",
        "id" to "values-in", "ur" to "values-ur", "kk" to "values-kk", "be" to "values-be",
    )

    private fun strings(dir: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val seen = mutableSetOf<String>()
        for (file in File(res, dir).listFiles().orEmpty().filter { it.extension == "xml" }) {
            val nodes = xml.parse(file).getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val item = nodes.item(i) as Element
                val key = item.getAttribute("name")
                assertTrue("Missing key in $file", key.isNotBlank())
                assertTrue("Duplicate $key in $file", seen.add(key))
                if (item.getAttribute("translatable") == "false") {
                    assertEquals("Non-translatable $key in $file", "values", dir)
                    continue
                }
                result[key] = item.textContent.removeSurrounding("\"")
            }
        }
        return result
    }

    // Check every percent sign, including repeated arguments and literal percentages.
    private val placeholder = Regex("""%%|%[1-9][0-9]*[$][sd]""")

    private fun arguments(id: String, text: String): List<String> {
        val tokens = placeholder.findAll(text).map { it.value }.toList()
        assertFalse("Malformed format in $id: $text", '%' in placeholder.replace(text, ""))
        return tokens.sorted()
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

    @Test fun translatedStatusAndRestorePromptsRetainTheirMeaning() {
        for (locale in listOf("kk", "ar")) {
            for ((key, text) in strings("values-$locale")) {
                assertFalse("$locale/$key", text.contains("симфон", ignoreCase = true) || text.contains("السمعة"))
            }
        }
        for (dir in languages.values) {
            val messages = strings(dir)
            for (key in listOf("editor_your_phone_will_reconnect_the_calling",
                "change_profile_rejected_check_the_active_sim", "change_some_settings_are_unconfirmed_refresh_sim",
                "boot_previous_sim_unavailable_nothing_changed", "boot_sim_unavailable_grant_phone_permission_and",
                "boot_sim_profile_is_still_loading_check", "sim_no_active_sims_found", "sim_loading_sims",
                "sim_android_did_not_return_a_sim", "restore_after_a_restart_signal_ims_will",
                "wireless_the_app_will_no_longer_apply", "editor_previous_call_settings_will_be_restored",
                "restore_android_may_restore_the_profile_itself", "ims_ims_access_unconfirmed_check_the_sim")) {
                val text = messages.getValue(key)
                assertTrue("$dir/$key", listOf("SIM", "सिम", "সিম", "سم").any { it in text })
            }
            assertTrue(dir, "VoWiFi" in messages.getValue("help_allow_wi_fi_calling_by_default"))
            val unconfirmed = messages.getValue("ims_ims_registered_voice_unconfirmed")
            assertTrue(dir, "IMS" in unconfirmed)
            assertFalse(dir, unconfirmed.contains(messages.getValue("voice_voice_unavailable"), ignoreCase = true))
            assertNotEquals(dir, messages.getValue("voice_unconfirmed"), messages.getValue("voice_voice_unavailable"))
            val prerequisites = messages.getValue("restore_android_may_restore_the_profile_itself")
            assertTrue(dir, "Android" in prerequisites && "signal-ims" in prerequisites)
            assertTrue(dir, "Wi-Fi" in prerequisites || "वाई-फ़ाई" in prerequisites)
            assertNotEquals(dir, messages.getValue("restore_after_a_restart_signal_ims_will"),
                messages.getValue("wireless_the_app_will_no_longer_apply"))
            assertFalse(dir, messages.getValue("wireless_pairing_port_found_1")
                .contains(messages.getValue("wireless_pairing_code"), ignoreCase = true))
        }
    }

    @Test fun allDeclaredLanguagesHaveEveryStringAndSameArguments() {
        val config = xml.parse(File(res, "xml/locales_config.xml")).getElementsByTagName("locale")
        val tags = (0 until config.length).map { (config.item(it) as Element).getAttribute("android:name") }
        assertEquals(languages.keys.sorted(), tags.sorted())
        val folders = res.listFiles().orEmpty().filter {
            it.name.startsWith("values") && File(it, "strings.xml").isFile
        }.map { it.name }
        assertEquals(languages.values.sorted(), folders.sorted())
        val english = strings("values")
        assertTrue(english.size >= 600)
        val expected = english.mapValues { (key, text) -> arguments("en/$key", text) }
        for (key in listOf("trace_attempt", "checked_seconds")) {
            assertEquals(key, listOf("%1\$d"), expected.getValue(key))
        }
        assertEquals(listOf("%%", "%1\$s"), expected.getValue("update_downloaded_1"))
        for ((language, dir) in languages) {
            val local = strings(dir)
            assertEquals("Missing keys in $language", emptySet<String>(), english.keys - local.keys)
            assertEquals("Extra keys in $language", emptySet<String>(), local.keys - english.keys)
            for ((key, text) in local) {
                val id = "$language/$key"
                assertTrue(id, text.isNotBlank())
                assertFalse(id, text.any { it == '⁇' || it == '�' })
                assertFalse(id, "..." in text)
                if (english.getValue(key).endsWith("…")) assertTrue(id, text.endsWith("…"))
                assertEquals(id, expected.getValue(key), arguments(id, text))
            }
        }
    }
}
