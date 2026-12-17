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

        fun notice(live: Snapshot?): Notice {
            val mismatch = when {
                switches != null -> live?.settings != switches.confirmed
                else -> {
                    val required = (profile?.applied?.mask ?: 0) and 3
                    required != 0 && (live?.settings?.bits ?: 0) and required != required
                }
            }
            return Notice(when {
                mismatch -> NoticeKind.MISMATCH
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
        val changed = record != null && Transaction(radio, calls).reapply(available())
        return Outcome(restored || changed, changed || (restored && profile.applied?.affectsIms() == true),
            profiles.load(), calls.load())
    }
}
