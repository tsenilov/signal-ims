package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.ui.*

internal class DisplayPlanTest {
    private val plus = mapOf(Option.LTE_PLUS to "false", Option.HIDE_LTE_PLUS to "true")
    private val labels = mapOf(Option.WIFI_NAME to "6", Option.WIFI_SHORT to "4", Option.WIFI_CALLING to "1")

    @Test fun onlyTypedDisplayKeysChangeAndNoImsRestartIsRequested() {
        for ((icon, hidden) in plus) for ((label, index) in labels) {
            val plan = Plan.session(icon.bit or label.bit)
            assertEquals(mapOf(LTE_HIDE to hidden, WFC_FORMAT to index), plan.values())
            assertEquals(plan, Plan.decode(plan.code))
            assertEquals(Check(plan), Check.parse("PROFILE1 ${plan.code}"))
            assertFalse(plan.affectsIms())
            assertFalse(needsImsRestart(null, plan, Settings(false, false), false))
            assertEquals(0, removedChoices(plan.mask, Option.LTE_PLUS.bit or Option.WIFI_CALLING.bit))
            assertEquals(plan.mask, removedChoices(plan.mask, 0))
        }
        assertFalse(LTE_HIDE in Plan.session(quickMask).values())
        assertEquals("6", Plan.session(quickMask).values()[WFC_FORMAT])
        for (group in listOf(plus.keys, labels.keys)) for (a in group) for (b in group) {
            assertEquals(a.bit or 3, a.toggle(b.bit or 3, true))
            if (a != b) assertThrows(IllegalArgumentException::class.java) { Plan.session(a.bit or b.bit) }
        }
    }

    @Test fun displayOnlyPlanKeepsItsLayerIfTheUnderlyingVoicePolicyChanged() {
        val old = Plan.session(Option.LTE_PLUS.bit)
        val next = Plan.session(Option.HIDE_LTE_PLUS.bit)
        val prior = fingerprint { null }
        val baseline = snapshotFingerprint { null }
        fun changed(key: String) = if (key == "carrier_volte_available_bool") "false" else null
        assertTrue(canRemoveForReplacement(old, next, baseline, prior) { null })
        assertFalse(canRemoveForReplacement(old, next, baseline, prior, ::changed))
        assertTrue(canRemoveForReplacement(old, null, baseline, prior, ::changed))
    }

    @Test fun editingAnUnrelatedOptionPreservesTheLegacyFormat() {
        val old = Plan(4096, true)
        val line = LineState(0, true, true, false, profileSaved = true, profileCode = old.code)
        assertEquals(Option.WIFI_SHORT.bit, line.initialSelection())
        assertEquals(old.values(), Plan.session(line.initialSelection()).values())
        assertEquals("4", Plan.session(line.initialSelection() or Option.VT.bit).values()[WFC_FORMAT])
        assertEquals(4096, line.copy(profileCode = Plan.session(4096).code).initialSelection())
    }

    @Test fun v2PreflightChecksTheNewlyVisibleKeyAndDoesNotRehashMaskedValues() {
        val before = Plan.session(Option.NR_BOTH.bit)
        val after = Plan.session(before.mask or Option.LTE_PLUS.bit)
        val baseline = snapshotFingerprint { if (it == LTE_HIDE) "true" else null }
        val record = ProfileRecord("a".repeat(32), fingerprint { null }, before, after, true,
            Settings(false, true), baseline)
        assertTrue(record.encode().startsWith("3 "))
        assertEquals(record, ProfileRecord.parse(record.encode()))
        assertThrows(IllegalArgumentException::class.java) { record.copy(extension = baseline.substringBefore(':')) }
        assertThrows(IllegalArgumentException::class.java) { ProfileRecord.parse("2" + record.encode().drop(1)) }
        assertTrue(canRemoveForReplacement(before, after, baseline, record.base) { when (it) { LTE_HIDE -> "true"; NR_MODES -> "[1, 2]"; else -> null } })
        assertFalse(canRemoveForReplacement(before, after, baseline, record.base) { null })
        assertFalse(baseline.matchesBaseline { null })
        assertTrue(baseline.substringBefore(':').matchesBaseline { if (it == LTE_HIDE) "false" else null })
        val changed = snapshotFingerprint { null }
        assertEquals(Check(null, record.base, changedExtension = changed),
            Check.parse("PROFILE1 CHANGED ${record.base} $changed"))
        val large = Plan.session(Option.HIDE_LTE_PLUS.bit or Option.WIFI_CALLING.bit or Option.VT.bit)
        assertTrue(record.copy(applied = large, next = large).encode().toByteArray().size <= 256)
    }
}
