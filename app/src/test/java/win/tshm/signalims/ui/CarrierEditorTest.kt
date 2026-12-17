package win.tshm.signalims.ui

import org.junit.Assert.*
import org.junit.Test
import win.tshm.signalims.control.*

internal class CarrierEditorTest {
    private val sim = LineState(1,true,true,false, restore = Settings(false,false), profileBase = "a".repeat(64))
    @Test fun savedVoiceSettingsOnSecondSlotDoNotDisableEditor() {
        assertTrue(sim.editableProfile())
        assertTrue(sim.copy(pending = true).editableProfile())
    }
    @Test fun conflictsUnknownStateAndCallsStillBlockEditing() {
        for (blocked in listOf(sim.copy(blocked = "call"),sim.copy(conflict = true),
            sim.copy(profileBase = null),sim.copy(profileError = "foreign"),sim.copy(profilePending = true),
            sim.copy(profileMissing = true),sim.copy(volte = null),sim.copy(vowifi = null)))
            assertFalse(blocked.editableProfile())
    }
    private val screenshot = sim.copy(vowifi = false, profileMissing = true, profileSaved = true,
        profilePending = true, initialCalls = Settings(true,false), nextCode = 3, restore = null)
    @Test fun cleanInterruptedScreenOffersLastChoiceAndCanReapply() {
        assertTrue(screenshot.editableProfile())
        assertEquals(Plan(3,true), screenshot.proposal())
        assertTrue(screenshot.copy(volte = false).editableProfile())
        assertFalse(screenshot.copy(profileError = "foreign").editableProfile())
        assertFalse(screenshot.copy(blocked = "call").editableProfile())
        assertFalse(screenshot.copy(conflict = true).editableProfile())
    }
    @Test fun directVoiceRequiresAllRequestedFlags() {
        val target = Plan(3,false)
        assertTrue(screenshot.copy(availableVoice = 3).canUseNative(target))
        assertFalse(screenshot.copy(availableVoice = 1).canUseNative(target))
        assertFalse(screenshot.copy(availableVoice = 3).canUseNative(Plan(7,false)))
    }
    @Test fun explicitSixOptionPresetDoesNotEnableRoamingOrCrossSim() {
        val fresh = sim.copy(restore = null)
        assertEquals(setOf(Option.LTE,Option.WIFI,Option.NR,Option.FOUR_G,Option.WIFI_ICON,Option.WIFI_NAME),
            Option.entries.filter { it.bit and fresh.initialSelection() != 0 }.toSet())
        assertTrue(fresh.quickApply(quickMask))
        assertFalse(fresh.quickApply(quickMask or Option.ROAM.bit))
        assertFalse(fresh.copy(blocked = "call").quickApply(quickMask))
        assertFalse(fresh.copy(conflict = true).quickApply(quickMask))
        assertFalse(screenshot.quickApply(quickMask))
        assertEquals(3,screenshot.initialSelection())
        val saved = sim.copy(profileSaved = true,profileCode = -2)
        assertEquals(2,saved.initialSelection())
        assertFalse(saved.quickApply(quickMask))
    }
    @Test fun oldAdbDenialOnlyOffersSelectedAvailableServicesWhichAreOff() {
        val old = screenshot.copy(legacyDenied = true, lastFailure = WRITE_DENIED_MESSAGE,availableVoice = 3)
        assertEquals(quickMask,old.initialSelection())
        assertTrue(old.quickApply(quickMask))
        assertEquals(2,old.availableSelection(quickMask))
        assertEquals(0,old.availableSelection(1))
        assertEquals(0,old.copy(availableVoice = 1).availableSelection(quickMask))
        assertEquals(0,old.copy(blocked = "call").availableSelection(quickMask))
        assertEquals(0,old.copy(profileError = "foreign").availableSelection(quickMask))
        assertEquals(0,old.copy(legacyDenied = false, lastFailure = null).availableSelection(quickMask))
    }
    @Test fun screenshotWithLteSwitchOnAndBothCarrierFlagsOffOffersNoWrite() {
        val denied = screenshot.copy(legacyDenied = true, lastFailure = WRITE_DENIED_MESSAGE,availableVoice = 0)
        val flags = profileFlags(true) { false }
        assertTrue(flags.bothVoiceBlocked())
        assertFalse(profileFlags(false) { false }.bothVoiceBlocked())
        assertEquals("Отключено в профиле",flags[ProfileFlag.VOLTE].voiceSummary())
        assertEquals(0,denied.availableSelection(quickMask))
        assertFalse(denied.canUseNative(Plan(1,false)))
        assertFalse(denied.canUseNative(Plan(2,false)))
    }
    @Test fun confirmedLtePreferenceAllowsDirectWifiOncePermitted() {
        val old = screenshot.copy(legacyDenied = true, lastFailure = WRITE_DENIED_MESSAGE,availableVoice = 2,
            initialCalls = Settings(false,false), restore = Settings(false,false))
        assertEquals(2,old.availableSelection(quickMask))
        assertEquals(0,old.copy(pending = true).availableSelection(quickMask))
    }
    @Test fun presetNeverTurnsIntoASubsetWhenOneVoiceServiceIsAvailable() {
        for (voice in 0..3) for (switches in 0..3) {
            val current = Settings.decode(switches)
            val fresh = sim.copy(volte = current.volte, vowifi = current.vowifi,
                restore = null, availableVoice = voice)
            assertTrue(fresh.quickApply(quickMask))
            assertEquals(0, fresh.availableSelection(quickMask))
            assertFalse(fresh.canUseNative(Plan.session(quickMask)))
            assertEquals(voice == 3, fresh.canUseNative(Plan.session(3)))
        }
    }
    @Test fun previouslyAttemptedPresetResumesOnVerifiedCleanProfile() {
        val old = screenshot.copy(nextCode = Plan.session(quickMask).code)
        assertTrue(old.quickApply(old.initialSelection()))
        assertFalse(old.copy(conflict = true).quickApply(quickMask))
        assertFalse(old.copy(profileError = "foreign").quickApply(quickMask))
        assertTrue(old.copy(vowifi = true).quickApply(quickMask))
        assertFalse(old.copy(pending = true).quickApply(quickMask))
    }
    @Test fun megafonAfter074ShowsApplyWithoutAskingForOldWifiState() {
        val today = screenshot.copy(vowifi = true, availableVoice = 0)
        assertTrue(today.cleanStart())
        assertTrue(today.editableProfile())
        assertTrue(today.quickApply(today.initialSelection()))
        assertEquals(quickMask, today.initialSelection())
        assertFalse(today.copy(profileMissing = false).cleanStart())
        assertFalse(today.copy(externalProfile = true).cleanStart())
        assertFalse(today.copy(restore = Settings(true,false)).cleanStart())
        assertFalse(today.copy(blocked = "call").cleanStart())
        assertFalse(today.copy(profileBase = null).cleanStart())
    }
    @Test fun everySettingIsListedOnceAndHasHelp() {
        val listed = groups.flatMap { it.second }
        assertEquals(Option.entries.size,listed.size)
        assertEquals(Option.entries.toSet(),listed.toSet())
        assertTrue(listed.all { it.explanation.length >= 50 })
        assertEquals(listed.size,listed.map { it.explanation }.distinct().size)
    }
}
