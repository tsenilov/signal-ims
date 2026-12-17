package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class CarrierPlanTest {
    private val token = "b".repeat(32)
    private val hint = "win.tshm.signalims.owner_string = $token"
    private val dump = """
        CarrierConfigLoader: test
        Phone Id = 0
         mConfigFromDefaultApp :
           carrier_volte_available_bool = false
         mPersistentOverrideConfigs : null
         mOverrideConfigs :
        Phone Id = 1
         mPersistentOverrideConfigs :
           $hint
           show_ims_registration_status_bool = true
         mOverrideConfigs : null
         mNoSimConfig : null
        mNumPhones=2
    """.trimIndent()
    private fun parse(text: String = dump, slot: Int = 1) = Layers.parse(text.lineSequence(), slot)

    @Test fun savedKeyNeedsSuccessfulPairingAndViceVersa() {
        assertFalse(hasSavedPair(false,false))
        assertFalse(hasSavedPair(true,false))
        assertFalse(hasSavedPair(false,true))
        assertTrue(hasSavedPair(true,true))
    }
    @Test fun newLabelWireFormatDoesNotChangeV1Ownership() {
        val old = Plan(4096,true)
        val new = Plan.session(4096)
        assertEquals("4",old.values()["wfc_spn_format_idx_int"])
        assertEquals("6",new.values()["wfc_spn_format_idx_int"])
        assertEquals(old,Plan.decode(4096))
        assertEquals(new,Plan.decode(new.code))
        val layers = Layers(emptyMap(),new.values() + (STAMP to token))
        assertTrue(layers.matches(token,new))
        assertFalse(layers.matches(token,Plan(4096,false)))
        assertEquals(Check(new),Check.parse("PROFILE1 ${new.code}"))
        for (invalid in listOf(8192,8193,16384,-99999,Int.MIN_VALUE))
            assertThrows(IllegalArgumentException::class.java) { Plan.decode(invalid) }
    }
    @Test fun onlySelectedGroupsAreWritten() {
        val lte = flags(1)
        assertEquals("true", lte["carrier_volte_available_bool"])
        assertEquals("false", lte["hide_enhanced_4g_lte_bool"])
        assertEquals("false", lte["carrier_volte_provisioning_required_bool"])
        assertEquals("true", flags(2)["carrier_wfc_ims_available_bool"])
        assertFalse(flags(2).keys.any { it.contains("roaming") })
        assertTrue(lte.keys.intersect(flags(2).keys).isEmpty())
        assertEquals(lte + flags(2), flags(3))
        assertEquals(mapOf("show_wifi_calling_icon_in_status_bar_bool" to "true"), flags(2048))
        assertEquals(mapOf("wfc_spn_format_idx_int" to "4"), flags(4096))
    }

    @Test fun catalogRoundTripsAndNeverTouchesEmergencyKeys() {
        assertEquals(13, Option.entries.map { it.bit }.distinct().size)
        for (option in Option.entries) {
            assertEquals(option.bit, option.toggle(0,true))
            assertEquals(0, option.toggle(option.bit,false))
            assertFalse(flags(option.bit).keys.any { "emergency" in it || "e911" in it })
        }
        for (mask in 1..8191) {
            if (mask and 1536 == 1536) continue
            assertEquals(Plan(mask,true), Plan.decode(mask))
            assertEquals(Plan(mask,false), Plan.decode(-mask))
        }
    }

    @Test fun radioLabelsAreExclusive() {
        assertEquals(1025, Option.FOUR_LTE.toggle(513, true))
        assertEquals(513, Option.FOUR_G.toggle(1025, true))
        for (mask in listOf(0, -1, 1536, 8192, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { flags(mask) }
        }
    }

    @Test fun selectRightSlotAndRecognizeRebootedPersistentLayer() {
        assertTrue(parse(slot = 0).matches(token,null))
        assertFalse(parse().matches(token,null))
        assertTrue(parse().matches(token,Plan(64,true)))
        assertFalse(parse().matches(token,Plan(64,false)))
        assertFalse(parse().matches("a".repeat(32),Plan(64,true)))
    }

    @Test fun rejectUnexpectedKeysInEitherLayerEvenWithCorrectMarker() {
        for (text in listOf(dump.replace(hint,"$hint\n  foreign = true"),
            dump.replace("mOverrideConfigs : null","mOverrideConfigs :\n  test = 1"),
            dump.replace("status_bool = true","status_bool = false"))) {
            assertFalse(parse(text).matches(token, Plan(64,true)))
        }
    }

    @Test fun failClosedOnTruncationUnknownFormatOrWrongSlot() {
        for (text in listOf("",dump.substringBefore("mNoSimConfig"),dump.replace("mOverrideConfigs", "unknown"),
            dump.replace(hint,"$hint\n  $hint"),dump.replace("Phone Id = 1","Phone Id = 3"))) {
            assertThrows(Exception::class.java) { parse(text) }
        }
    }

    @Test fun noAmbiguousReplyCanConfirmAWrite() {
        for (reply in listOf("PROFILE1 UNAVAILABLE","PROFILE1 MISMATCH","PROFILE1 FOREIGN","PROFILE1 0 ",
            "PROFILE1 3\nPROFILE1 3", "PROFILE1 1536", "PROFILE1 0 " + "X".repeat(64))) {
            assertThrows(ControlError::class.java) { Check.parse(reply) }
        }
        assertEquals(Check(Plan(3,false)), Check.parse("noise\nPROFILE1 -3\r\n"))
    }

    @Test fun absentAndFalseHaveDifferentBaselines() {
        assertNotEquals(fingerprint { null },fingerprint { "false" })
        assertNotEquals(fingerprint { "false" },fingerprint { if ("wfc" in it) "true" else "false" })
    }
}
