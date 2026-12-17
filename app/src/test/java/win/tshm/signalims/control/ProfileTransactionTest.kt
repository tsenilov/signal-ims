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
    override fun load() = file
    override fun save(record: ProfileRecord?) {
        if (reject) throw ControlError("disk")
        file = record?.let { ProfileRecord.parse(it.encode()) }
    }
    override fun inspect(record: ProfileRecord?) = state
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
    @Test fun diskFailurePreventsAnyWrite() {
        reject = true
        assertThrows(ControlError::class.java) { apply() }
        assertEquals(0,writes)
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
