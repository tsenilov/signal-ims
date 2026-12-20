package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class ProfileTransactionTest : CarrierPort, ProfileStore {
    private val base = "d".repeat(64)
    private val pristine = Check(null, base)
    private var state = pristine
    private val initial = Settings(false,true)
    private val actual = Plan(1,true)
    private val tx = ProfileTransaction(this, this)
    private var file: ProfileRecord? = null
    private var reject = false
    private var lost = false
    private var ignored = false
    private var writes = 0
    private var extra = "e".repeat(64)
    override fun extensionBase() = extra
    override fun load() = file
    override fun save(record: ProfileRecord?) {
        if (reject) throw ControlError("disk")
        file = record?.let { ProfileRecord.parse(it.encode()) }
    }
    override fun inspect(record: ProfileRecord?): Check {
        if (state == pristine && record?.extension != null && record.extension != extra)
            return Check(null, base, changedExtension = extra)
        return state
    }
    private var observedCarrier: ((String) -> String?)? = null
    override fun preflightReplacement(intent: ProfileRecord) {
        observedCarrier?.let { read ->
            if (!canRemoveForReplacement(requireNotNull(intent.applied), intent.next, intent.extension, intent.base, read))
                throw ControlError(NoticeKind.STALE)
        }
    }

    @Test fun exposedNrChangeBlocksPlusReplacementBeforeJournalling() {
        val original = Plan.session(Option.LTE.bit or Option.LTE_PLUS.bit)
        val replacement = Plan.session(Option.LTE.bit or Option.HIDE_LTE_PLUS.bit)
        extra = snapshotFingerprint { if (it == NR_MODES) "[1]" else null }
        apply(original)
        val before = file
        val written = writes
        observedCarrier = { if (it == NR_MODES) "[2]" else null }
        for (next in listOf(replacement, Plan.session(Option.LTE.bit))) {
            assertThrows(ControlError::class.java) { tx.apply(original, next, base, initial) }
            assertEquals(before, file)
            assertEquals(Check(original), state)
            assertEquals(written, writes)
        }
        assertTrue(canRemoveForReplacement(original, null, extra, base, requireNotNull(observedCarrier)))
    }

    private var calls = initial
    override fun settings() = calls
    override fun install(record: ProfileRecord, plan: Plan) {
        assertEquals(file,record)
        assertTrue(record.pending)
        assertEquals(pristine,state)
        writes++
        if (!ignored) state = Check(plan)
        if (lost) throw ControlError("lost")
    }
    override fun remove(record: ProfileRecord, plan: Plan) {
        assertEquals(file, record)
        assertTrue(record.pending)
        assertEquals(plan,state.plan)
        writes++
        state = pristine
        if (lost) throw ControlError("lost")
    }
    private fun apply(plan: Plan = actual) = tx.apply(null,plan,base,initial)
    @Test fun replacePreservesOriginalAndRemovesDeselectedOptions() {
        apply()
        val before = file!!
        val wifi = Plan(2,false)
        tx.apply(actual,wifi,base,initial)
        assertEquals(3,writes)
        assertEquals(Check(wifi),state)
        assertEquals(before.copy(applied = wifi),file)
        assertTrue(tx.rollback(file!!))
        assertNull(file)
        assertEquals(pristine,state)
    }
    @Test fun plusUpgradeRequiresTheExactDisplayBaselineOnBootThenRollsBack() {
        val old = Plan.session(Option.NR_SA.bit)
        apply(old)
        val second = requireNotNull(file)
        val target = Plan.session(old.mask or Option.HIDE_LTE_PLUS.bit or Option.WIFI_CALLING.bit)
        extra += ":" + "f".repeat(64)
        tx.apply(old, target, base, initial)
        val third = requireNotNull(file)
        assertEquals(second.copy(applied = target, extension = extra), third)
        state = pristine
        extra = extra.dropLast(1) + "0"
        assertThrows(ControlError::class.java) { tx.restore(true) }
        assertEquals(3, writes)
        extra = requireNotNull(third.extension)
        assertTrue(tx.restore(true))
        assertEquals(third, file)
        tx.apply(target, old, base, initial)
        assertEquals(second, file)
        extra = extra.substringBefore(':')
        assertTrue(tx.rollback(second))
        assertNull(file)
    }

    @Test fun diskFailurePreventsAnyWrite() {
        reject = true
        assertThrows(ControlError::class.java) { apply() }
        assertEquals(0,writes)
    }
    @Test fun oldLayerUpgradesAndBootChecksBothBaselinesBeforeRestore() {
        apply()
        val old = requireNotNull(file)
        val target = Plan.session(3 or Option.NR_BOTH.bit or Option.NR_PLUS.bit)
        tx.apply(actual, target, base, initial)
        val upgraded = requireNotNull(file)
        assertEquals(old.copy(applied = target, extension = extra), upgraded)
        assertTrue(upgraded.encode().startsWith("2 "))
        state = pristine
        extra = "a".repeat(64)
        assertThrows(ControlError::class.java) { tx.restore(true) }
        assertEquals(3, writes)
        extra = "e".repeat(64)
        assertTrue(tx.restore(true))
        assertEquals(upgraded, file)
        tx.apply(target, actual, base, initial)
        assertEquals(old.encode(), requireNotNull(file).encode())
        assertTrue(tx.rollback(requireNotNull(file)))
        assertNull(file)
    }

    @Test fun newLayerRollbackAndInterruptedMigrationPreserveOriginalCalls() {
        val target = Plan.session(Option.NR_NSA.bit or Option.NR_SIGNAL.bit or Option.VT.bit)
        apply(target)
        assertTrue(tx.rollback(requireNotNull(file)))
        assertNull(file)
        apply()
        lost = true
        assertThrows(ControlError::class.java) { tx.apply(actual, target, base, initial) }
        assertEquals(extra, file?.extension)
        assertThrows(ControlError::class.java) { tx.restore(true) }
        lost = false
        assertTrue(tx.rollback(requireNotNull(file)))
        assertNull(file)
    }

    @Test fun changedCleanExtensionAllowsOnlyConfirmedRollbackAndKeepsCallEvidence() {
        val target = Plan.session(Option.NR_BOTH.bit)
        apply(target)
        val saved = requireNotNull(file)
        extra = "a".repeat(64)
        state = pristine
        val clean = Check.parse("PROFILE1 CHANGED $base $extra")
        assertEquals(clean, inspect(saved))
        assertThrows(ControlError::class.java) { tx.restore(true) }
        assertThrows(ControlError::class.java) { tx.resumeMissing(saved, target, initial) }
        assertThrows(ControlError::class.java) { tx.rollback(saved) }
        assertThrows(ControlError::class.java) { tx.rollback(saved, "c".repeat(64)) }
        calls = Settings(true, true)
        assertFalse(tx.rollback(saved, extra))
        assertEquals(saved, file)
        assertEquals(1, writes)
        calls = initial
        assertTrue(tx.rollback(saved, extra))
        assertNull(file)
        assertEquals(1, writes)
    }

    @Test fun underlyingChangeRevealedByRemovalIsAcceptedOnlyForRollback() {
        val target = Plan.session(Option.NR_NSA.bit)
        apply(target)
        extra = "a".repeat(64)
        assertTrue(tx.rollback(requireNotNull(file)))
        assertEquals(2, writes)
        assertNull(file)
        apply(target)
        extra = "c".repeat(64)
        assertThrows(ControlError::class.java) { tx.apply(target, Plan.session(3), base, initial) }
        val interrupted = requireNotNull(file)
        assertTrue(interrupted.pending)
        assertFalse(inspect(interrupted).cleared(interrupted))
        assertEquals(4, writes)
        assertTrue(tx.rollback(interrupted, extra))
        assertEquals(4, writes)
        assertNull(file)
    }

    @Test fun matchingChangedExtensionCannotClearAnotherCarrierOrUnknownLayer() {
        val target = Plan.session(Option.VT.bit)
        apply(target)
        val record = requireNotNull(file)
        val changed = "a".repeat(64)
        state = Check(null, "f".repeat(64), changedExtension = changed)
        assertThrows(ControlError::class.java) { tx.rollback(record, changed) }
        state = Check(Plan.session(1))
        assertThrows(ControlError::class.java) { tx.rollback(record, changed) }
        assertThrows(ControlError::class.java) { Check.parse("PROFILE1 CHANGED $base") }
        assertEquals(record, file)
        assertEquals(1, writes)
    }
    @Test fun lostReplyLeavesRecoverableIntentAndNeverRetriesAtBoot() {
        lost = true
        assertThrows(ControlError::class.java) { apply() }
        assertTrue(file!!.pending)
        assertThrows(ControlError::class.java) { tx.restore() }
        assertEquals(1,writes)
        lost = false
        tx.rollback(file!!)
        assertEquals(2,writes)
        assertNull(file)
    }
    @Test fun readbackMismatchCanBeClosedWithoutClearingAnything() {
        ignored = true
        assertThrows(ControlError::class.java) { apply() }
        tx.rollback(file!!)
        assertEquals(1,writes)
        assertNull(file)
    }
    @Test fun lostRemovalIsNotRepeated() {
        apply()
        lost = true
        assertThrows(ControlError::class.java) { tx.rollback(file!!) }
        assertTrue(file!!.pending)
        tx.rollback(file!!)
        assertEquals(2,writes)
        assertNull(file)
    }
    @Test fun interruptedReplacementCanOnlyRollBack() {
        apply()
        lost = true
        assertThrows(ControlError::class.java) { tx.apply(actual,Plan(2,true),base,initial) }
        assertThrows(ControlError::class.java) { tx.restore() }
        tx.rollback(file!!)
        assertNull(file)
        assertEquals(2,writes)
    }
    @Test fun untouchedPersistentProfileIsNeverWrittenTwice() {
        apply()
        assertFalse(tx.restore())
        assertEquals(1,writes)
    }
    @Test fun bootReappliesOnlyToOriginalBaseline() {
        apply()
        val before = file
        state = pristine
        assertTrue(tx.restore())
        assertEquals(before,file)
        assertFalse(tx.restore())
        assertEquals(2,writes)
    }
    @Test fun changedCarrierOrForeignProfileStopsRestoreAndRollback() {
        apply()
        for (other in listOf(Check(null,"a".repeat(64)), Check(Plan(128,true)))) {
            state = other
            assertThrows(ControlError::class.java) { tx.restore() }
            assertThrows(ControlError::class.java) { tx.rollback(file!!) }
            assertEquals(1,writes)
        }
    }
    @Test fun sessionRestoreWithExplicitBootOptInRequiresExactCleanBase() {
        val temporary = Plan(3,false)
        apply(temporary)
        state = Check(null, "a".repeat(64))
        assertThrows(ControlError::class.java) { tx.restore(sessionOptIn = true) }
        assertEquals(1,writes)
        state = pristine
        assertTrue(tx.restore(sessionOptIn = true))
        assertEquals(Check(temporary),state)
        assertFalse(tx.restore(sessionOptIn = true))
        assertEquals(2,writes)
    }
    @Test fun deniedWriteIsDistinguishedFromReadFailureAndUnchangedState() {
        val messages = listOf("DENIED","WRITE_DENIED","WRITE_UNSUPPORTED","UNCHANGED","WRITE_ERROR","WRITE_REJECTED").map {
            code -> assertThrows(ControlError::class.java) { Check.parse("PROFILE1 $code") }.message
        }
        assertEquals(messages.size,messages.distinct().size)
    }
    @Test fun temporaryProfileIsNotReapplied() {
        apply(Plan(3,false))
        state = pristine
        assertThrows(ControlError::class.java) { tx.restore() }
        tx.rollback(file!!)
        assertEquals(1,writes)
    }
    @Test fun staleConfirmationIsRejected() {
        assertThrows(ControlError::class.java) { tx.apply(null,actual,base,Settings(true,true)) }
        assertEquals(0,writes)
        apply()
        val stale = file!!
        tx.apply(actual, Plan(3,true),base,initial)
        assertThrows(ControlError::class.java) { tx.rollback(stale) }
        assertEquals(3,writes)
    }
    @Test fun neverForgetOriginalIfSettingsDoNotMatchAfterClearing() {
        apply()
        calls = Settings(true,true)
        assertFalse(tx.rollback(file!!))
        assertEquals(initial,file!!.initial)
        assertTrue(file!!.pending)
        calls = initial
        assertTrue(tx.rollback(file!!))
        assertEquals(2,writes)
        assertNull(file)
    }
    @Test fun exactOwnedLayersCanBeRemovedEvenIfAndroidIgnoredTheEffectiveValues() {
        apply()
        state = Check.parse("PROFILE1 INACTIVE 1")
        assertFalse(state.effective)
        assertThrows(ControlError::class.java) { tx.restore() }
        assertThrows(ControlError::class.java) { tx.apply(actual,Plan(2,true),base,initial) }
        assertTrue(tx.rollback(file!!))
        assertNull(file)
        assertEquals(2,writes)
    }
}
