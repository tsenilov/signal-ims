package win.tshm.signalims.control

import win.tshm.signalims.R
import win.tshm.signalims.localized
internal data class Snapshot(
    val volte: Boolean?, val vowifi: Boolean?, val registered: Boolean?,
    val lteVoice: Boolean? = null, val wifiVoice: Boolean? = null, val nrVoice: Boolean? = null,
) {
    // Voice capability is scoped to the current IMS transport. A saved preference
    // or a generic IMS registration is insufficient evidence of calling service.
    val confirmedVoice: Int get() = if (registered == true)
        Settings(lteVoice == true, wifiVoice == true).bits or (if (nrVoice == true) 4 else 0) else 0

    val technologies get() = listOfNotNull(
        "VoLTE".takeIf { confirmedVoice and 1 != 0 },
        "VoWiFi".takeIf { confirmedVoice and 2 != 0 },
        "VoNR".takeIf { confirmedVoice and 4 != 0 },
    ).joinToString(" + ")

    fun registrationStatus(): String = when {
        registered == null -> localized(R.string.boot_ims_unknown, "IMS · Нет данных")
        registered == false -> localized(R.string.ims_ims_not_registered, "IMS · Нет регистрации")
        confirmedVoice >= 4 -> "IMS · $technologies"
        confirmedVoice == 3 -> localized(R.string.ims_ims_volte_and_vowifi_available, "IMS · Доступны VoLTE и VoWiFi")
        confirmedVoice == 2 -> localized(R.string.ims_ims_vowifi_available, "IMS · Доступен VoWiFi")
        confirmedVoice == 1 -> localized(R.string.ims_ims_volte_available, "IMS · Доступен VoLTE")
        else -> localized(R.string.ims_ims_registered_voice_unconfirmed, "IMS · Есть регистрация. Звонки не подтверждены")
    }

    val settings: Settings?
        get() = if (volte != null && vowifi != null) Settings(volte, vowifi) else null

    // A handover invalidates the first voice route as well as optional services.
    fun afterServices(stillRegistered: Boolean?, sameRoute: Boolean?): Snapshot =
        if (stillRegistered == true && sameRoute == true) this
        else Snapshot(volte, vowifi, false.takeIf { stillRegistered == false })

    fun encode() = (if (nrVoice == null) "SIGNAL1 " else "SIGNAL2 ") +
        listOf(volte, vowifi, registered, lteVoice, wifiVoice, nrVoice)
            .take(if (nrVoice == null) 5 else 6).joinToString("") {
        when (it) { true -> "1"; false -> "0"; null -> "?" }
    }

    companion object {
        fun parse(output: String): Snapshot {
            val row = output.lineSequence().map { it.trim() }
                .filter { it.startsWith("SIGNAL1 ") || it.startsWith("SIGNAL2 ") }.singleOrNull()
            if (row == null || !Regex("SIGNAL1 [01?]{3}([01?]{2})?|SIGNAL2 [01?]{6}").matches(row)) {
                val message = localized(R.string.ims_ims_access_unconfirmed_check_the_sim, "Android не подтвердил доступ к IMS. Проверьте SIM и версию системы.")
                throw if (row == "SIGNAL1 ERROR") ControlError(message) else MissingSnapshot(message)
            }
            val message = row.substringAfter(" ")
            fun at(index: Int) = when (message.getOrNull(index)) { '1' -> true; '0' -> false; else -> null }
            return Snapshot(at(0), at(1), at(2), at(3), at(4), at(5))
        }
    }
}
