package win.tshm.signalims.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TransactionTest {
    private val original = Settings(volte = false, vowifi = false)
    private val volte = original.copy(volte = true)
    private val vowifi = original.copy(vowifi = true)
    private val both = Settings(volte = true, vowifi = true)

    @Test
    fun savesSnapshotBeforeWritingEitherSettingAndKeepsOriginalAcrossApplies() {
        val rig = Rig()

        rig.transaction.apply(original, both)

        assertEquals(2, rig.radio.writes.size)
        val first = rig.radio.writes.first()
        val second = rig.radio.writes.last()
        for (write in rig.radio.writes) {
            assertEquals(Record(original, write.expected, write.next), write.record)
            assertTrue(
                (write.expected.volte != write.next.volte) xor
                    (write.expected.vowifi != write.next.vowifi)
            )
        }
        assertEquals(original, first.expected)
        assertEquals(first.next, second.expected)
        assertEquals(both, second.next)
        assertEquals(Record(original, both), rig.store.record)

        rig.transaction.apply(both, vowifi)

        assertEquals(vowifi, rig.radio.current)
        assertEquals(Record(original, both, vowifi), rig.radio.writes.last().record)
        assertEquals(Record(original, vowifi), rig.store.record)
    }

    @Test
    fun deletesRecordAfterRollbackReadback() {
        val rig = Rig(volte, Record(original, volte))
        rig.store.beforeDelete = {
            assertTrue(rig.radio.reads.any { read ->
                read.writes == 1 && read.settings == original
            })
        }

        rig.transaction.rollback(original)

        assertEquals(original, rig.radio.current)
        assertNull(rig.store.record)
    }

    @Test
    fun foreignChangeBlocksApplyAndRollback() {
        val record = Record(original, volte)
        val rig = Rig(both, record)

        assertThrows(Exception::class.java) { rig.transaction.apply(volte, original) }
        assertThrows(Exception::class.java) { rig.transaction.rollback(original) }

        assertTrue(rig.radio.writes.isEmpty())
        assertEquals(both, rig.radio.current)
        assertEquals(record, rig.store.record)
    }

    @Test
    fun saveFailureBeforeWriteLeavesRadioUntouched() {
        val rig = Rig()
        rig.store.rejectSave = true

        assertThrows(Exception::class.java) { rig.transaction.apply(original, volte) }

        assertTrue(rig.radio.writes.isEmpty())
        assertEquals(original, rig.radio.current)
        assertNull(rig.store.record)
    }

    @Test
    fun ignoredWriteFailsAndDoesNotConfirmRequestedSettings() {
        val rig = Rig()
        rig.radio.ignoreWrite = true

        assertThrows(Exception::class.java) { rig.transaction.apply(original, volte) }

        assertTrue(rig.radio.writes.isNotEmpty())
        assertEquals(original, rig.radio.current)
        assertTrue(rig.store.record?.confirmed != volte)
    }

    @Test
    fun failedSecondWriteCompensatesAfterReadOrLeavesManualRollbackAvailable() {
        val rig = Rig()
        rig.radio.rejectWriteNumber = 2

        assertThrows(Exception::class.java) { rig.transaction.apply(original, both) }

        assertTrue(rig.radio.writes.size >= 2)
        val first = rig.radio.writes.first()
        if (rig.radio.current == original) {
            val compensation = rig.radio.writes.last()
            assertEquals(first.next, compensation.expected)
            assertEquals(original, compensation.next)
            assertTrue(rig.radio.reads.any { it.writes == 2 && it.settings == first.next })
        } else {
            assertEquals(first.next, rig.radio.current)
            assertNotNull(rig.store.record)
            Transaction(rig.radio, rig.store).rollback(original)
            assertEquals(original, rig.radio.current)
            assertNull(rig.store.record)
        }
    }

    @Test
    fun unreadableOutcomeAfterWriteDoesNotTriggerAnotherWrite() {
        val rig = Rig()
        rig.radio.failReadsAfterWrite = true

        assertThrows(Exception::class.java) { rig.transaction.apply(original, both) }

        assertEquals(1, rig.radio.writes.size)
        assertNotNull(rig.store.record)
        assertEquals(original, rig.store.record?.original)
    }

    @Test
    fun restartedTransactionCanRollbackPendingChangeThatReachedRadio() {
        val rig = Rig(volte, Record(original, original, volte))

        rig.transaction.rollback(original)

        assertEquals(original, rig.radio.current)
        assertNull(rig.store.record)
    }

    @Test
    fun restartedTransactionRejectsRollbackWhenRadioMatchesNeitherConfirmedNorPending() {
        val record = Record(original, original, volte)
        val rig = Rig(vowifi, record)

        assertThrows(Exception::class.java) { rig.transaction.rollback(original) }

        assertTrue(rig.radio.writes.isEmpty())
        assertEquals(vowifi, rig.radio.current)
        assertEquals(record, rig.store.record)
    }

    private class Rig(current: Settings = Settings(false, false), record: Record? = null) {
        val store = FakeStore(record)
        val radio = FakeRadio(current, store)
        val transaction = Transaction(radio, store)
    }

    private class FakeStore(var record: Record?) : Store {
        var rejectSave = false
        var beforeDelete: (() -> Unit)? = null

        override fun load(): Record? = record

        override fun save(value: Record?) {
            check(!rejectSave)
            if (value == null) beforeDelete?.invoke()
            record = value
        }
    }

    private data class Read(val writes: Int, val settings: Settings)

    private data class Write(val expected: Settings, val next: Settings, val record: Record?)

    private class FakeRadio(var current: Settings, private val store: FakeStore) : Radio {
        val reads = mutableListOf<Read>()
        val writes = mutableListOf<Write>()
        var failReadsAfterWrite = false
        var ignoreWrite = false
        var rejectWriteNumber: Int? = null

        override fun read(): Settings {
            check(!failReadsAfterWrite || writes.isEmpty())
            reads += Read(writes.size, current)
            return current
        }

        override fun write(expected: Settings, next: Settings) {
            writes += Write(expected, next, store.load())
            check(current == expected)
            check(writes.size != rejectWriteNumber)
            if (!ignoreWrite) current = next
        }
    }
}
