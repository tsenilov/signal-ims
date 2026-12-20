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
        assertEquals(23, Option.entries.map { it.bit }.distinct().size)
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
        assertEquals("24b3a5b2b19217b8dd9caf5ca3a28d79eed96b53d60d92b61a19ea0ca177daec", fingerprint { null })
        assertEquals("c3c71b9de3b9dead008c8c62f59c695a4b6d2af1fa82d19df97e89fb9fc9f88d", extensionFingerprint { null })
        assertEquals(fingerprint { null }, fingerprint { if (it in extensionKeys) "changed" else null })
        assertNotEquals(extensionFingerprint { null }, extensionFingerprint { if (it == NR_MODES) "[1, 2]" else null })
        assertNotEquals(extensionFingerprint { null }, extensionFingerprint { if (it == NR_ICONS) "-" else null })
        assertNotEquals(fingerprint { null },fingerprint { "false" })
        assertNotEquals(fingerprint { "false" },fingerprint { if ("wfc" in it) "true" else "false" })
    }

    @Test fun nrModesAreExclusiveAndPreserveUnrelatedChoices() {
        val modes = mapOf(Option.NR_BOTH to "[1, 2]", Option.NR_NSA to "[1]", Option.NR_SA to "[2]")
        val existing = 7 or 4096 or Option.VT.bit
        for ((mode, value) in modes) {
            for (prev in modes.keys) {
                assertEquals(existing or mode.bit, mode.toggle(existing or prev.bit, true))
                if (prev != mode) assertThrows(IllegalArgumentException::class.java) {
                    Plan.session(mode.bit or prev.bit)
                }
            }
            assertEquals(mapOf(NR_MODES to value), flags(mode.bit))
            val plan = Plan.session(existing or mode.bit or Option.NR_PLUS.bit or Option.NR_SIGNAL.bit)
            assertEquals(plan, Plan.decode(plan.code))
            assertEquals(Check(plan), Check.parse("PROFILE1 ${plan.code}"))
            assertEquals(Check(plan, effective = false), Check.parse("PROFILE1 INACTIVE ${plan.code}"))
            assertEquals("6", plan.values()["wfc_spn_format_idx_int"])
        }
        assertEquals(mapOf(VIDEO_CALLS to "true"), flags(Option.VT.bit))
        assertTrue(Plan.session(Option.VT.bit).affectsIms())
        assertFalse(Plan.session(Option.NR_PLUS.bit or Option.NR_SIGNAL.bit).affectsIms())
        assertEquals(mapOf(NR_ICONS to "connected_mmwave:5G_Plus,connected:5G",
            NR_BANDWIDTH to "110000"), flags(Option.NR_PLUS.bit))
        assertEquals(mapOf(NR_THRESHOLDS to "[-128, -118, -108, -98]"), flags(Option.NR_SIGNAL.bit))
        assertFalse(extensionKeys.any { "pco" in it || "provision" in it || "bands" in it })
    }

    @Test fun arraysRequireExactLayerContentsAndOwnership() {
        val plan = Plan(Option.NR_BOTH.bit or Option.NR_SIGNAL.bit, true)
        val sample = dump.replace("show_ims_registration_status_bool = true",
            "$NR_MODES = [1, 2]\n  $NR_THRESHOLDS = [-128, -118, -108, -98]")
        assertTrue(parse(sample).matches(token, plan))
        for (wrong in listOf("[I@abcd", "[1]", "[2, 1]", "[1, 2, 2]", "null"))
            assertFalse(parse(sample.replace("[1, 2]", wrong)).matches(token, plan))
        for (bad in listOf("[1, 2, 3]", "[1, 1]", "[01]", "[1,2]", "[I@abcd", "[+1]"))
            assertThrows(IllegalArgumentException::class.java) { parseProfileArray(NR_MODES, bad) }
        for (bad in listOf("[-141, -90, -80, -70]", "[-125, -125, -60, -50]", "[-100, -90]"))
            assertThrows(IllegalArgumentException::class.java) { parseProfileArray(NR_THRESHOLDS, bad) }
    }
}
