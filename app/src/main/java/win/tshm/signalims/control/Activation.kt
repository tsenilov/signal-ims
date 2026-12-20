package win.tshm.signalims.control

// A saved preference is not a lock on CarrierConfig. Reconcile only the two known
// endpoints of an interrupted setter (or the original pair), after explicit confirmation.
internal class Activation(
    private val port: CarrierPort,
    private val profiles: ProfileStore,
    private val radio: Radio,
    private val calls: Store,
) {
    fun apply(previous: Plan?, target: Plan, base: String, expected: Settings, shownBackup: Settings?,
              missing: ProfileRecord? = null, startClean: Boolean = false) {
        val record = calls.load()
        if (record?.original != shownBackup || radio.read() != expected ||
            (record != null && !record.matches(expected) && expected != record.original))
            throw ControlError(NoticeKind.CONFLICT)
        val profile = profiles.load()
        if (startClean) {
            if (missing == null || profile != missing || previous != null || missing.base != base || record != null)
                throw ControlError(NoticeKind.STALE)
            ProfileTransaction(port, profiles).startClean(missing, target, expected, calls)
        } else if (missing != null) {
            if (profile != missing || previous != null || missing.base != base ||
                (expected != missing.initial && record == null)) throw ControlError(NoticeKind.STALE)
            ProfileTransaction(port, profiles).resumeMissing(missing, target, expected)
        } else if (previous == target) {
            // Recheck, never clear and rewrite an already verified overlay just to reconnect IMS.
            if (profile == null || profile.pending || profile.applied != target || profile.base != base ||
                port.inspect(profile) != Check(target)) throw ControlError(NoticeKind.STALE)
        } else {
            ProfileTransaction(port, profiles).apply(previous, target, base, expected, record?.original ?: expected)
        }

        enable(previous, target, expected, record)
    }

    // Only native call preferences, when the requested voice services are already available.
    // Recheck availability in the controller and verify no overlay before touching preferences.
    fun available(target: Plan, base: String, expected: Settings, shownBackup: Settings?,
                  missing: ProfileRecord?, availableMask: Int) {
        if (target.mask and 3 != target.mask || target.mask and availableMask != target.mask ||
            profiles.load() != missing || (missing != null && missing.base != base))
            throw ControlError(NoticeKind.STALE)
        val record = calls.load()
        if (record?.original != shownBackup || radio.read() != expected ||
            (record != null && !record.matches(expected) && expected != record.original))
            throw ControlError(NoticeKind.CONFLICT)
        if (missing != null) {
            if (calls.load() != record) throw ControlError(NoticeKind.CONFLICT)
            ProfileTransaction(port, profiles).resumeMissing(missing, null, expected, record)
        }
        else if (port.inspect(null) != Check(null, base)) throw ControlError(NoticeKind.STALE)
        if (radio.read() != expected) throw ControlError(NoticeKind.CONFLICT)
        enable(null, target, expected, record)
    }

    private fun enable(previous: Plan?, target: Plan, expected: Settings, record: Record?) {
        // A newly available service may have switched on via the carrier default. A change to
        // a preference outside the old/new profile is not ours to adopt or overwrite.
        val current = radio.read()
        val affected = ((previous?.mask ?: 0) or target.mask) and 3
        if ((current.bits xor expected.bits) and affected.inv() != 0 || calls.load() != record)
            throw ControlError(NoticeKind.CONFLICT)
        // The profile can flip a default before our first setter. Preserve the
        // pre-profile pair even when the OS enabled both services on its own.
        if (record != null || current != expected) {
            if (radio.read() != current || calls.load() != record) throw ControlError(NoticeKind.CONFLICT)
            val original = record?.original ?: profiles.load()?.initial ?: expected
            val confirmed = if (current == original) null else Record(original, current)
            if (confirmed != record) calls.save(confirmed)
        }
        // Enable the explicitly confirmed voice services only. Never disable a service
        // when its override is deselected. Each setter has its own intent and readback.
        val enabled = Settings.decode(current.bits or (target.mask and 3))
        if (enabled != current) Transaction(radio, calls).apply(current, enabled)
        if (radio.read() != enabled) throw ControlError(NoticeKind.CONFLICT)
    }
}

private val IMS_OPTIONS = 63 or Option.VT.bit
internal fun Plan.affectsIms(): Boolean = mask and IMS_OPTIONS != 0

internal fun needsImsRestart(previous: Plan?, target: Plan, calls: Settings, direct: Boolean): Boolean {
    val profileChanged = !direct && ((previous?.mask ?: 0) xor target.mask) and IMS_OPTIONS != 0
    return profileChanged || target.mask and 3 and calls.bits.inv() != 0
}

// Re-enable the previous opt-in only after both journals and their live endpoints agree.
internal fun previousVerified(
    profile: ProfileRecord?, calls: Record?, base: String, initial: Settings,
    profiles: ProfileStore, store: Store, carrier: CarrierPort, radio: Radio
): Boolean {
    if (profile == null && calls == null) return false
    if (profile != null && (profile.pending || profile.applied == null || profile.base != base)) return false
    if (calls != null && (calls.pending != null || calls.confirmed != initial)) return false
    if (calls == null && profile?.initial != initial) return false
    val expected = if (profile == null) Check(null, base) else Check(profile.applied)
    return profiles.load() == profile && store.load() == calls &&
        carrier.inspect(profile) == expected && radio.read() == initial
}
