package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

class NrPolicyTest {
    @Test fun missingOrUnfamiliarPolicyIsNeverPresentedAsDisabled() {
        assertEquals(NrPolicy.Unknown, nrPolicy(null))
        assertEquals(NrPolicy.Unknown, nrPolicy(intArrayOf(1, 3)))
        assertEquals(NrPolicy.Disabled, nrPolicy(intArrayOf()))
    }

    @Test fun modesAreIndependentAndOrderDoesNotMatter() {
        assertEquals(NrPolicy.Nsa, nrPolicy(intArrayOf(1)))
        assertEquals(NrPolicy.Sa, nrPolicy(intArrayOf(2)))
        assertEquals(NrPolicy.Both, nrPolicy(intArrayOf(1, 2)))
        assertEquals(NrPolicy.Both, nrPolicy(intArrayOf(2, 1, 2)))
    }

    @Test fun observedModesNeverExpandThePresetOrLegacyOwnership() {
        assertFalse(NR_MODES in profileKeys)
        assertTrue(NR_MODES in extensionKeys)
        for (mode in nrModes) assertEquals(0, quickMask and mode.bit)
        assertFalse(NR_MODES in Plan.session(quickMask).values())
    }

    @Test fun switchingModesOnlyReplacesTheSelectedMode() {
        val unrelated = quickMask or Option.NR_PLUS.bit or Option.NR_SIGNAL.bit or Option.VT.bit
        assertEquals(0, quickMask and (NR_MODE_MASK or Option.NR_PLUS.bit or Option.NR_SIGNAL.bit or Option.VT.bit))
        for (initial in nrModes) for (choice in nrModes) {
            val next = selectNrMode(unrelated or initial.bit, choice)
            assertEquals(unrelated or choice.bit, next)
            assertEquals(choice.toggle(unrelated or initial.bit, true), next)
            assertEquals(unrelated, selectNrMode(next, null))
            assertEquals(choice == Option.NR_NSA, warnNsaVoice(next))
            assertFalse(warnNsaVoice(next and Option.NR.bit.inv()))
        }
        assertThrows(IllegalArgumentException::class.java) { selectNrMode(unrelated, Option.VT) }
    }

    @Test fun newFeaturesRequireExplicitSelectionAndConfirmation() {
        val row = LineState(0, true, true, true, profileBase = "a".repeat(64), availableVoice = 3)
        assertEquals(quickMask, row.initialSelection())
        for (option in nrModes + listOf(Option.NR_PLUS, Option.NR_SIGNAL, Option.VT)) {
            val draft = row.initialSelection() or option.bit
            assertFalse(row.quickApply(draft))
            assertFalse(row.canUseNative(Plan.session(draft)))
            assertEquals(draft, row.copy(profileSaved = true, profileCode = Plan.session(draft).code).initialSelection())
        }
    }

    @Test fun foreignPoliciesUseTypedEvidenceForAllRequiredValues() {
        val values = mapOf(NR_MODES to intArrayOf(2, 1), VIDEO_CALLS to true,
            NR_ICONS to "connected_mmwave:5G_Plus,connected:5G", NR_BANDWIDTH to 110000,
            NR_THRESHOLDS to intArrayOf(-128, -118, -108, -98))
        val resolved = observedOptions(values::get)
        for (display in listOf(Option.NR_PLUS, Option.NR_SIGNAL))
            assertEquals("Как в signal-ims", resolved[display])
        for (enabled in listOf(Option.NR_BOTH, Option.VT))
            assertEquals("Вкл.", resolved[enabled])
        assertEquals("Выкл.", resolved[Option.NR_SA])
        val unknown = observedOptions((values - NR_BANDWIDTH + (NR_MODES to intArrayOf(3)) +
            (NR_THRESHOLDS to false) + (VIDEO_CALLS to 1))::get)
        for (unavailable in listOf(Option.NR_BOTH, Option.NR_PLUS, Option.NR_SIGNAL, Option.VT))
            assertEquals("Нет данных", unknown[unavailable])
        assertEquals("Другие значения", observedOptions((values + (NR_BANDWIDTH to 0))::get)[Option.NR_PLUS])
        val reordered = values + (NR_ICONS to "connected:5G,connected_mmwave:5G_Plus")
        assertEquals("Другие значения", observedOptions(reordered::get)[Option.NR_PLUS])
        val otherBars = values + (NR_THRESHOLDS to intArrayOf(-125, -115, -105, -95))
        assertEquals("Другие значения", observedOptions(otherBars::get)[Option.NR_SIGNAL])
        assertEquals("Нет данных", observedOptions((values + (NR_ICONS to ""))::get)[Option.NR_PLUS])
        assertEquals("Нет данных", observedOptions((values - NR_THRESHOLDS)::get)[Option.NR_SIGNAL])
    }
}
