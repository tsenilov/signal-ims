package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class ActivationTest : Radio, CarrierPort {
    private val none = Settings(false,false)
    private val lte = Settings(true,false)
    private val wifi = Settings(false,true)
    private val both = Settings(true,true)
    private val base = "d".repeat(64)
    private val plan = Plan(3,true)
    private var live = none
    private var effect: Settings? = null
    private var overlay: Plan? = null
    private val events = mutableListOf<String>()
    private val calls = object : Store {
        var record: Record? = null
        override fun load() = record
        override fun save(value: Record?) { record = value }
    }
    private val profiles = object : ProfileStore {
        var record: ProfileRecord? = null
        override fun load() = record
        override fun save(record: ProfileRecord?) { this.record = record }
    }
    private val activation = Activation(this, profiles, this, calls)
    override fun extensionBase() = "1".repeat(64)
    override fun read() = live
    override fun settings() = read()
    override fun inspect(record: ProfileRecord?) = overlay?.let { Check(it) } ?: Check(null,base)
    override fun install(record: ProfileRecord, plan: Plan) {
        assertTrue(profiles.load()!!.pending)
        assertNull(overlay)
        overlay = plan
        events.add("profile")
        effect?.let { live = it }
    }
    override fun remove(record: ProfileRecord, plan: Plan) {
        assertEquals(overlay,plan)
        overlay = null
        events.add("clear")
    }
    override fun write(expected: Settings, next: Settings) {
        assertEquals(expected,live)
        assertEquals(next,calls.load()?.pending)
        events.add("calls ${next.bits}")
        live = next
    }
    private fun apply(target: Plan = plan) =
        activation.apply(overlay,target,base,live,calls.load()?.original)

    @Test fun displayChangesAloneDoNotResetVoice() {
        val active = Plan.session(7 or 512)
        val edited = Plan.session(7 or 1024 or 2048 or 4096)
        assertFalse(needsImsRestart(active, edited, both, false))
        assertTrue(needsImsRestart(active, edited, lte, false))
        assertTrue(needsImsRestart(active, Plan.session(3), both, false))
        assertTrue(needsImsRestart(null, plan, lte, true))
        assertFalse(needsImsRestart(null, plan, both, true))
    }

    @Test fun resumeOnlyForAnIntactConfirmedPlan() {
        apply()
        val profile = profiles.load()!!
        val saved = calls.load()
        fun safe() = previousVerified(profile, saved, base, both, profiles, calls, this, this)
        assertTrue(safe())
        live = lte
        assertFalse(safe())
        live = both
        overlay = null
        assertFalse(safe())
        overlay = plan
        profiles.save(profile.copy(pending = true))
        assertFalse(safe())
        profiles.save(profile)
        calls.save(null)
        assertFalse(safe())
    }

    private fun interrupted(): ProfileRecord {
        live = lte
        return ProfileRecord("c".repeat(32),base,null,plan,true,lte).also { profiles.save(it) }
    }
    @Test fun secondSlotOldPendingJournalCanApplyWithIdenticalCallsWithoutClearing() {
        val missing = interrupted()
        val session = Plan(3,false)
        activation.apply(null, session,base,lte,null,missing)
        assertEquals(listOf("profile","calls 3"),events)
        assertEquals(session,profiles.load()?.applied)
        assertEquals(lte,profiles.load()?.initial)
        Transaction(this,calls).rollback(lte)
        assertTrue(ProfileTransaction(this, profiles).rollback(profiles.load()!!))
        assertEquals(lte,live)
    }
    @Test fun oldPendingJournalCanChooseADifferentService() {
        val missing = interrupted()
        val target = Plan(2,false)
        activation.apply(null,target,base,lte,null,missing)
        assertEquals(target,profiles.load()?.applied)
        assertEquals(listOf("profile","calls 3"),events)
    }
    @Test fun megafonAfter074UsesCurrentPreferencesOnExplicitApplyAndNeverDisablesWifi() {
        val missing = interrupted()
        live = both
        val target = Plan.session(1+2+4+512+2048+4096)
        activation.apply(null,target,base,both,null,missing,startClean = true)
        assertEquals(listOf("profile"),events)
        assertEquals(both,profiles.load()?.initial)
        assertNotEquals(missing.token,profiles.load()?.token)
        assertTrue(ProfileTransaction(this, profiles).rollback(profiles.load()!!))
        assertEquals(both,live)
    }
    @Test fun freshApplyNeverClaimsChangedCarrierOrExistingCallJournal() {
        val missing = interrupted()
        live = both
        overlay = plan
        assertThrows(ControlError::class.java) {
            activation.apply(null,Plan.session(3),base,both,null,missing,true)
        }
        overlay = null
        calls.save(Record(lte,both))
        assertThrows(ControlError::class.java) {
            activation.apply(null,Plan.session(3),base,both,lte,missing,true)
        }
        assertTrue(events.isEmpty())
        assertEquals(missing, profiles.load())
    }
    @Test fun lateProfileArrivalCannotBeClearedOrOverwrittenByRetry() {
        val missing = interrupted()
        overlay = plan
        assertThrows(ControlError::class.java) { activation.apply(null, Plan(2,false),base,lte,null,missing) }
        assertEquals(missing,profiles.load())
        assertTrue(events.isEmpty())
    }
    @Test fun unknownCallChangeAfterInterruptedAttemptBlocksRetry() {
        val missing = interrupted()
        live = wifi
        assertThrows(ControlError::class.java) { activation.apply(null, plan,base,wifi,null,missing) }
        assertEquals(missing,profiles.load())
        assertTrue(events.isEmpty())
    }
    @Test fun nativeServicesNeedNoCarrierWriteAndCanRollback() {
        val missing = interrupted()
        activation.available(Plan(3,false),base,lte,null,missing,3)
        assertNull(profiles.load())
        assertEquals(listOf("calls 3"),events)
        assertEquals(Record(lte,both),calls.load())
        Transaction(this,calls).rollback(lte)
        assertEquals(lte,live)
    }
    @Test fun deniedProfileWithConfirmedCallsKeepsTheOriginalForRollback() {
        val missing = interrupted().copy(initial = none)
        profiles.save(missing)
        calls.save(Record(none,lte))
        activation.available(Plan(2,false),base,lte,none,missing,2)
        assertEquals(listOf("calls 3"),events)
        assertNull(profiles.load())
        assertEquals(Record(none,both),calls.load())
        assertTrue(Transaction(this,calls).rollback(none))
        assertEquals(none,live)
    }
    @Test fun conflictingBackupsAreNeverCombined() {
        val missing = interrupted().copy(initial = none)
        profiles.save(missing)
        calls.save(Record(wifi,lte))
        assertThrows(ControlError::class.java) {
            activation.available(Plan(2,false),base,lte,wifi,missing,2)
        }
        assertTrue(events.isEmpty())
        assertEquals(missing,profiles.load())
        assertEquals(Record(wifi,lte),calls.load())
    }
    @Test fun nativeServicesRespectAvailabilityAndNonVoiceOptions() {
        val missing = interrupted()
        for (choice in listOf(2,3,5,64)) {
            assertThrows(ControlError::class.java) {
                activation.available(Plan(choice,false),base,lte,null,missing,1)
            }
        }
        assertEquals(missing,profiles.load())
        assertTrue(events.isEmpty())
    }
    @Test fun previouslyEnabledNativeServiceHasNoRedundantWrite() {
        live = lte
        activation.available(Plan(1,false),base,lte,null,null,1)
        assertNull(profiles.load())
        assertTrue(events.isEmpty())
    }
    @Test fun previousUserSwitchesNoLongerBlockProfileAndOriginalSurvivesFullRollback() {
        calls.save(Record(none,lte))
        live = lte
        apply()
        assertEquals(listOf("profile","calls 3"),events)
        assertEquals(none,profiles.load()?.initial)
        assertEquals(Record(none,both),calls.load())
        Transaction(this,calls).rollback(none)
        assertTrue(ProfileTransaction(this,profiles).rollback(profiles.load()!!))
        assertEquals(none,live)
        assertNull(overlay)
        assertNull(calls.load())
    }
    @Test fun bothAlreadyOnStillWritesTheMissingProfile() {
        live = both
        calls.save(Record(none,both))
        apply()
        assertEquals(listOf("profile"),events)
        assertEquals(Record(none,both),calls.load())
    }
    @Test fun failedFirstSetterCanBeReconciledByExplicitProfileConfirmation() {
        calls.save(Record(none,none,lte))
        apply()
        assertEquals(listOf("profile","calls 1","calls 3"),events)
        assertEquals(Record(none,both),calls.load())
    }
    @Test fun lostReplyIsNotRepeatedWhenSetterTookEffect() {
        calls.save(Record(none,none,lte))
        live = lte
        apply()
        assertEquals(listOf("profile","calls 3"),events)
    }
    @Test fun foreignValueBlocksAllWrites() {
        calls.save(Record(none,lte))
        live = wifi
        assertThrows(ControlError::class.java) { apply() }
        assertTrue(events.isEmpty())
        assertNull(profiles.load())
    }
    @Test fun staleBackupBlocksAllWrites() {
        calls.save(Record(none,lte))
        live = lte
        assertThrows(ControlError::class.java) { activation.apply(null,plan,base,live,null) }
        assertTrue(events.isEmpty())
    }
    @Test fun noRedundantSettersForChangedDefaults() {
        effect = both
        apply()
        assertEquals(listOf("profile"),events)
        assertEquals(none,profiles.load()?.initial)
    }
    @Test fun systemDefaultsAreReversibleEvenWithoutAnExplicitSetter() {
        live = lte
        effect = both
        apply(Plan.session(3))
        assertEquals(Record(lte, both), calls.load())
        assertEquals(listOf("profile"), events)
        Transaction(this, calls).rollback(lte)
        assertTrue(ProfileTransaction(this, profiles).rollback(profiles.load()!!))
        assertEquals(lte, live)
        assertNull(calls.load())
    }
    @Test fun partialDefaultThenSetterStillRestoresThePreProfilePair() {
        effect = lte
        apply(Plan.session(3))
        assertEquals(Record(none, both), calls.load())
        assertEquals(listOf("profile", "calls 3"), events)
        Transaction(this, calls).rollback(none)
        assertTrue(ProfileTransaction(this, profiles).rollback(profiles.load()!!))
        assertEquals(none, live)
    }
    @Test fun selectingOnlyWifiLeavesLteUntouched() {
        apply(Plan(2,true))
        assertEquals(wifi,live)
        assertEquals(listOf("profile","calls 2"),events)
    }
    @Test fun changingProfileAfterSwitchesPreservesFirstBaseline() {
        apply(Plan(1,true))
        apply(plan)
        assertEquals(both,live)
        assertEquals(none,profiles.load()?.initial)
        assertEquals(none,calls.load()?.original)
        assertEquals(listOf("profile","calls 1","clear","profile","calls 3"),events)
    }
    @Test fun matchingPlanDoesNotClearAndRewriteProfile() {
        apply()
        Transaction(this,calls).apply(both,lte)
        events.clear()
        apply()
        assertEquals(listOf("calls 3"),events)
    }
    @Test fun unselectedSettingDriftDoesNotTriggerAWrite() {
        effect = wifi
        assertThrows(ControlError::class.java) { apply(Plan(1,true)) }
        assertEquals(listOf("profile"),events)
        assertNotNull(profiles.load())
    }
    @Test fun cosmeticOptionsDoNotRestartImsOrChangeCallSettings() {
        val style = Plan(2048,true)
        assertFalse(style.affectsIms())
        assertTrue(plan.affectsIms())
        apply(style)
        assertEquals(none,live)
        assertEquals(listOf("profile"),events)
    }

    @Test fun changingNetworkOrVideoNeverEnablesVoicePreferences() {
        for (option in listOf(Option.NR_BOTH, Option.NR_NSA, Option.NR_SA, Option.NR_PLUS,
            Option.NR_SIGNAL, Option.VT)) {
            val selection = Plan.session(option.bit)
            assertEquals(option == Option.VT, needsImsRestart(overlay, selection, live, false))
            apply(selection)
            assertEquals(none, live)
            assertNull(calls.load())
            assertEquals(selection, overlay)
        }
        assertFalse(events.any { it.startsWith("calls") })
    }
}
