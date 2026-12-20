package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
// The carrier profile and Android's call switches have distinct journals. A modem
// restart is never evidence of registration, and registration says nothing about ownership.
internal class BootRecovery(
    private val carrier: CarrierPort,
    private val profiles: ProfileStore,
    private val radio: Radio,
    private val calls: Store,
) {
    data class Outcome(
        val changed: Boolean, val restart: Boolean,
        val profile: ProfileRecord?, val switches: Record?,
    ) {
        fun summary(live: Snapshot?): String = notice(live).render()

        private val required = if (switches != null) 3 else (profile?.applied?.mask ?: 0) and 3
        private val expected = switches?.confirmed?.bits ?: required

        private fun checkSwitches(live: Snapshot?): NoticeKind? {
            val known = Settings(live?.volte != null, live?.vowifi != null).bits and required
            val actual = Settings(live?.volte == true, live?.vowifi == true).bits
            return when {
                (actual xor expected) and known != 0 -> NoticeKind.MISMATCH
                known != required -> NoticeKind.READBACK_MISSING
                else -> null
            }
        }

        fun needsRecheck(live: Snapshot?): Boolean = when (checkSwitches(live)) {
            NoticeKind.READBACK_MISSING -> true
            NoticeKind.MISMATCH -> false
            // The shared check already allowed 30 seconds for registration.
            // A definite negative is a result, not a reason to reconnect.
            else -> restart && expected != 0 && live?.registered != false && (live?.confirmedVoice ?: 0) == 0
        }

        fun notice(live: Snapshot?): Notice {
            return Notice(checkSwitches(live) ?: when {
                changed -> NoticeKind.RESTORED
                else -> NoticeKind.CURRENT
            }, live = live)
        }
    }

    fun restore(optedIn: Boolean, available: () -> Int): Outcome {
        val record = calls.load()
        val profile = profiles.load()
        if (!optedIn || record?.pending != null || profile?.pending == true ||
            (profile == null && record == null)) throw ControlError(localized(R.string.boot_open_signal_ims_to_check_your, "Откройте signal-ims и проверьте выбранные параметры."))
        if (record != null && radio.read().let { it != record.confirmed && it != record.original })
            throw ControlError(NoticeKind.CONFLICT)
        if (profile == null && carrier.inspect(null).plan != null) throw ExternalProfile()
        if (calls.load() != record || profiles.load() != profile) throw ControlError(NoticeKind.STALE)
        val restored = profile != null && ProfileTransaction(carrier, profiles).restore(sessionOptIn = optedIn)
        if (record != null && record != calls.load()) throw ControlError(NoticeKind.CONFLICT)
        // The policy query can block while Android reloads the profile. Never
        // adopt a different journal as the target of an unattended transition.
        val changed = if (record == null) false else {
            val voice = available()
            if (record != calls.load() || profiles.load() != profile) throw ControlError(NoticeKind.CONFLICT)
            Transaction(radio, calls).reapply(voice)
        }
        if (record != calls.load() || profiles.load() != profile) throw ControlError(NoticeKind.CONFLICT)
        return Outcome(restored || changed, changed || (restored && profile.applied?.affectsIms() == true),
            profile, record)
    }
}
