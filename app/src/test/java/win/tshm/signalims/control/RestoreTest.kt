package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class RestoreTest : Radio, Store {
    private val from = Settings(false, true)
    private val to = Settings(true, false)
    private var current = from
    private var record: Record? = Record(from, to)
    private val writes = mutableListOf<Settings>()
    private val tx = Transaction(this, this)

    override fun load() = record
    override fun save(value: Record?) { record = value }
    override fun read() = current
    override fun write(expected: Settings, next: Settings) {
        assertEquals(current, expected)
        assertEquals(record?.pending, next)
        writes += next
        current = next
    }

    @Test fun completeResetEnablesNewPathBeforeDisablingOldOne() {
        assertTrue(tx.reapply(3))
        assertEquals(listOf(Settings(true, true), to), writes)
        assertEquals(Record(from, to), record)
        tx.rollback(from)
        assertEquals(from, current)
        assertNull(record)
    }

    @Test fun availabilityIsCheckedOnlyForTheServiceBeingEnabled() {
        assertThrows(ControlError::class.java) { tx.reapply(2) }
        assertTrue(writes.isEmpty())
        assertEquals(Record(from,to),record)
        assertTrue(tx.reapply(1))
        assertTrue(tx.rollback(from))
    }

    @Test fun rollbackAlreadyAtBaselineNeedsNoImsRestart() {
        assertFalse(tx.rollback(from))
        assertNull(record)
        assertTrue(writes.isEmpty())
    }

    @Test fun alreadyAppliedDoesNotWrite() {
        current = to
        assertFalse(tx.reapply(3))
        assertTrue(writes.isEmpty())
    }

    @Test fun externalChangeIsPreserved() {
        current = Settings(true, true)
        assertThrows(ControlError::class.java) { tx.reapply(3) }
        assertTrue(writes.isEmpty())
    }

    @Test fun pendingOperationDisablesAutomaticWrites() {
        record = Record(from, from, Settings(true, true))
        assertThrows(ControlError::class.java) { tx.reapply(3) }
        assertTrue(writes.isEmpty())
    }

    @Test fun noSnapshotNoAutomaticWrite() {
        record = null
        assertThrows(ControlError::class.java) { tx.reapply(3) }
        assertTrue(writes.isEmpty())
    }

    @Test fun explicitRollbackClosesAnAlreadyRestoredSnapshotWithoutWriting() {
        tx.rollback(from)
        assertTrue(writes.isEmpty())
        assertNull(record)
    }

    @Test fun unknownRegistrationIsNotFalse() {
        val scope = listOf(null, true, false)
        for (a in scope) for (b in scope) for (c in scope) {
            val value = Snapshot(a, b, c)
            assertEquals(value, Snapshot.parse("diagnostic\n" + value.encode() + "\r\n"))
            if (a == null || b == null) assertNull(value.settings)
        }
    }

    @Test fun genericRegistrationAndPreferencesDoNotConfirmVoice() {
        for (reg in listOf(null,false,true)) {
            val value = Snapshot(true,true,reg)
            assertEquals(0,value.confirmedVoice)
            assertFalse(value.registrationStatus().contains("VoWiFi"))
        }
        assertEquals(0,Snapshot(true,true,false,true,true).confirmedVoice)
        assertEquals(0,Snapshot.parse("SIGNAL1 111").confirmedVoice)
    }

    @Test fun voiceCapabilitiesAreReadSeparatelyPerTransport() {
        val wifi = Snapshot.parse("SIGNAL1 11101")
        val lte = Snapshot.parse("SIGNAL1 11110")
        assertEquals(2,wifi.confirmedVoice)
        assertEquals(1,lte.confirmedVoice)
        assertTrue(wifi.registrationStatus().contains("VoWiFi"))
        assertTrue(lte.registrationStatus().contains("VoLTE"))
        assertEquals(3,Snapshot.parse("SIGNAL1 11111").confirmedVoice)
        for (a in listOf(null,false,true)) for (b in listOf(null,false,true)) {
            val data = Snapshot(true,false,true,a,b)
            assertEquals(data, Snapshot.parse(data.encode()))
        }
        for (s in listOf("1110","1112?","111001")) assertThrows(ControlError::class.java) {
            Snapshot.parse("SIGNAL1 $s")
        }
    }

    @Test fun malformedOrDuplicateOutputIsNotSuccess() {
        for (input in listOf("", "SIGNAL1 ERROR", "SIGNAL1 12", "SIGNAL1 000\nSIGNAL1 111", "SIGNAL1 ?00a")) {
            assertThrows(ControlError::class.java) { Snapshot.parse(input) }
        }
    }
}
