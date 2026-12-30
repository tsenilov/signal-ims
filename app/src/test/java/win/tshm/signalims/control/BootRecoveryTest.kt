package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

internal class BootRecoveryTest : Radio, CarrierPort {
    private val before = Settings(true,false)
    private val both = Settings(true,true)
    private val base = "3".repeat(64)
    private val desired = Plan.session(3)
    private var service = before
    private var overlay: Plan? = null
    private var external = false
    private var afterProfile: Settings? = null
    private val events = mutableListOf<String>()
    private val profiles = object : ProfileStore {
        var record: ProfileRecord? = ProfileRecord("f".repeat(32),base,desired,null,false,before)
        override fun load() = record
        override fun save(record: ProfileRecord?) { this.record = record }
    }
    private val calls = object : Store {
        var record: Record? = Record(before,both)
        override fun load() = record
        override fun save(value: Record?) { record = value }
    }
    private val restore = BootRecovery(this,profiles,this,calls)
    override fun read() = service
    override fun settings() = read()
    override fun write(expected: Settings, next: Settings) {
        assertEquals(service,expected)
        assertEquals(next,calls.load()?.pending)
        events += "switch"
        service = next
    }
    override fun inspect(record: ProfileRecord?): Check {
        if (external) throw ExternalProfile()
        return overlay?.let { Check(it) } ?: Check(null,base)
    }
    override fun install(record: ProfileRecord, plan: Plan) {
        assertTrue(profiles.load()!!.pending)
        assertNull(overlay)
        overlay = plan
        events += "apply"
        afterProfile?.let { service = it }
    }
    override fun remove(record: ProfileRecord, plan: Plan) {
        assertEquals(plan,overlay)
        overlay = null
        events += "clear"
    }
    @Test fun sessionRebootRechecksAfterWriteThenCanRollBackBothJournals() {
        val outcome = restore.restore(true) { if (overlay == desired) 3 else 0 }
        assertTrue(outcome.changed)
        assertTrue(outcome.restart)
        assertEquals(listOf("apply","switch"),events)
        assertTrue(outcome.summary(Snapshot.parse("SIGNAL1 11101")).contains("Доступен VoWiFi"))
        assertTrue(outcome.summary(Snapshot.parse("SIGNAL1 11000")).contains("Нет регистрации"))
        assertTrue(outcome.summary(Snapshot.parse("SIGNAL1 10110")).contains("Проверьте переключатели"))
        Transaction(this,calls).rollback(before)
        assertTrue(ProfileTransaction(this,profiles).rollback(profiles.load()!!))
        assertEquals(before,service)
        assertNull(overlay)
        assertNull(profiles.load())
        assertNull(calls.load())
    }
    @Test fun missingReadbackIsNotAMismatchAndRecheckCannotRepeatWrites() {
        val result = restore.restore(true) { 3 }
        assertEquals(NoticeKind.READBACK_MISSING, result.notice(null).kind)
        assertTrue(result.needsRecheck(null))
        assertTrue(result.needsRecheck(Snapshot.parse("SIGNAL1 1?101")))
        assertTrue(result.needsRecheck(Snapshot.parse("SIGNAL1 11000"), settling = true))
        assertFalse(result.needsRecheck(Snapshot.parse("SIGNAL1 11000")))
        assertTrue(result.needsRecheck(Snapshot.parse("SIGNAL1 11?00")))
        assertTrue(result.needsRecheck(Snapshot.parse("SIGNAL1 11100")))
        assertFalse(result.needsRecheck(Snapshot.parse("SIGNAL1 11110")))
        assertFalse(result.needsRecheck(Snapshot.parse("SIGNAL1 ?0101")))
        assertEquals(NoticeKind.MISMATCH, result.notice(Snapshot.parse("SIGNAL1 ?0101")).kind)
        assertEquals(listOf("apply", "switch"), events)
    }

    @Test fun unrelatedUnknownPreferenceDoesNotInvalidateASingleService() {
        profiles.save(profiles.load()!!.copy(applied = Plan.session(Option.LTE.bit)))
        calls.save(null)
        val result = restore.restore(true) { error("not needed") }
        val lte = Snapshot.parse("SIGNAL1 1?110")
        assertFalse(result.needsRecheck(lte))
        assertEquals(NoticeKind.RESTORED, result.notice(lte).kind)
    }

    @Test fun restoredDefaultsAvoidSecondSetterOrRepeatedProfile() {
        afterProfile = both
        val first = restore.restore(true) { 3 }
        assertTrue(first.restart)
        val second = restore.restore(true) { 3 }
        assertFalse(second.restart)
        assertFalse(second.changed)
        assertEquals(listOf("apply"),events)
    }
    @Test fun foreignProfileProtectsEvenASwitchOnlyBackup() {
        external = true
        assertThrows(ExternalProfile::class.java) { restore.restore(true) { 3 } }
        profiles.save(null)
        assertThrows(ExternalProfile::class.java) { restore.restore(true) { 3 } }
        assertTrue(events.isEmpty())
    }
    @Test fun optedOutOrUncertainOperationNeverReplays() {
        assertThrows(ControlError::class.java) { restore.restore(false) { 3 } }
        profiles.save(profiles.load()!!.copy(pending = true))
        assertThrows(ControlError::class.java) { restore.restore(true) { 3 } }
        assertTrue(events.isEmpty())
    }
    @Test fun unsupportedVoiceNeverTriggersAnUnattendedSetter() {
        profiles.save(null)
        assertThrows(ControlError::class.java) { restore.restore(true) { 1 } }
        assertTrue(events.isEmpty())
    }
    @Test fun policyReadCannotRetargetRecoveryToADifferentJournal() {
        overlay = desired
        val old = calls.load()
        assertThrows(ControlError::class.java) {
            restore.restore(true) {
                calls.save(Record(before, Settings(false, false)))
                3
            }
        }
        calls.save(old)
        assertThrows(ControlError::class.java) {
            restore.restore(true) {
                profiles.save(null)
                3
            }
        }
        assertEquals(before, service)
        assertTrue(events.isEmpty())
    }
    @Test fun cosmeticOnlyDoesNotRestartAndNoDataDoesNotClaimVoice() {
        profiles.save(profiles.load()!!.copy(applied = Plan.session(Option.FOUR_G.bit)))
        calls.save(null)
        val result = restore.restore(true) { error("not needed") }
        assertFalse(result.restart)
        assertTrue(result.summary(null).contains("Нет данных"))
        assertEquals(listOf("apply"),events)
    }
    @Test fun outsideSwitchChangeStopsBeforeProfileWrite() {
        service = Settings(false,false)
        assertThrows(ControlError::class.java) { restore.restore(true) { 3 } }
        assertTrue(events.isEmpty())
    }

    @Test fun megafonPresetWithBothPreferencesAlreadyEnabledOnlyRestoresProfileOnce() {
        val preset = Plan.session(win.tshm.signalims.ui.quickMask)
        profiles.save(profiles.load()!!.copy(applied = preset, initial = both))
        service = both
        calls.save(null)
        val first = restore.restore(true) { error("no preference changes") }
        assertTrue(first.restart)
        assertEquals(preset, overlay)
        assertEquals(16, preset.values().size)
        assertEquals("6", preset.values()["wfc_spn_format_idx_int"])
        assertFalse(preset.values().keys.any { "roaming" in it || "cross_sim" in it })
        assertNull(calls.load())
        assertFalse(restore.restore(true) { error("no preference changes") }.changed)
        assertEquals(listOf("apply"), events)
        assertTrue(first.summary(Snapshot.parse("SIGNAL1 11110")).contains("Доступен VoLTE"))
        assertTrue(first.summary(Snapshot.parse("SIGNAL1 11101")).contains("Доступен VoWiFi"))
    }

    @Test fun missingSubscriptionCanReturnForOneReadOnlyRetry() {
        val id = Identity(10, 0, 100, true)
        assertEquals(ReadbackLine.WAIT, id.readbackLine(null, true))
        assertEquals(ReadbackLine.WAIT, id.readbackLine(emptyList(), true))
        assertEquals(ReadbackLine.CURRENT, id.readbackLine(listOf(id), true))
        assertTrue(events.isEmpty())
    }

    @Test fun replacementOrOptOutStopsReadback() {
        val id = Identity(10, 0, 100, true)
        assertEquals(ReadbackLine.CHANGED, id.readbackLine(listOf(id.copy(subId = 12)), true))
        assertEquals(ReadbackLine.CHANGED, id.readbackLine(listOf(id.copy(slot = 1)), true))
        assertEquals(ReadbackLine.CHANGED, id.readbackLine(listOf(id), false))
        assertEquals(ReadbackLine.CHANGED, id.readbackLine(null, false))
    }

    @Test fun rebootReappliesOnlySelectedNetworkOptionsAndNeverRetriesTheWrite() {
        calls.save(null)
        for (option in listOf(Option.NR_BOTH, Option.NR_NSA, Option.NR_SA, Option.NR_PLUS,
            Option.NR_SIGNAL, Option.VT)) {
            events.clear()
            val target = Plan.session(option.bit)
            profiles.save(ProfileRecord("f".repeat(32), base, target, null, false, before, "1".repeat(64)))
            val outcome = restore.restore(true) { error("No voice toggle requested") }
            assertTrue(outcome.changed)
            assertEquals(option == Option.VT, outcome.restart)
            assertEquals(target, overlay)
            assertFalse(restore.restore(true) { error("Unexpected call change") }.changed)
            assertEquals(listOf("apply"), events)
            assertTrue(ProfileTransaction(this, profiles).rollback(profiles.load()!!))
            assertNull(overlay)
            assertEquals(before, service)
            assertEquals(listOf("apply", "clear"), events)
        }
    }

    @Test fun routineChecksStayInHistoryButEitherSimCanRequireAttention() {
        val system = Notice(NoticeKind.SYSTEM_RESTORED, 1)
        val current = Notice(NoticeKind.CURRENT, 2, Snapshot(true, true, true, wifiVoice = true))
        assertFalse(listOf(system, current).needsBootNotification())
        assertTrue(listOf(current.copy(live = null)).needsBootNotification())
        assertTrue(listOf(current.copy(live = Snapshot(true, true, true))).needsBootNotification())
        assertTrue(listOf(system, current.copy(kind = NoticeKind.RESTORED)).needsBootNotification())
        for (kind in NoticeKind.entries - setOf(NoticeKind.SYSTEM_RESTORED, NoticeKind.CURRENT)) {
            assertTrue(kind.name, listOf(Notice(kind, 1), current).needsBootNotification())
        }
    }
}
