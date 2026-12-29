package win.tshm.signalims.control

import android.os.IBinder
import android.os.Process
import android.telephony.ims.feature.MmTelFeature.MmTelCapabilities

/**
 * Runs once as Android shell via the phone's own authorized wireless debugging connection.
 * All inputs are decimal integers. The entry point has no arbitrary command or config interface.
 */
object PhoneTool {
    @JvmStatic
    fun main(args: Array<String>) {
        runCommand(args, standalone = true)
    }

    // The combined reader owns its process and still has a profile to emit.
    internal fun readForProfile(sub: Int, slot: Int) {
        runCommand(arrayOf(sub.toString(), slot.toString(), "2"), standalone = false)
    }

    private fun runCommand(args: Array<String>, standalone: Boolean) {
        try {
            check(Process.myUid() == 2000)
            require(args.size in 2..4)
            val sub = args[0].toInt()
            val slot = args[1].toInt()
            require(sub in 0 until Int.MAX_VALUE && slot >= 0)
            val phone = SystemInterface("phone", "ITelephony")
            val subs = SystemInterface("isub", "ISub")
            fun checkSlot() = check(subs.call("getSlotIndex", sub) == slot)
            val details = args.size == 3 && args[2] == "2"
            if (args.size == 3 && !details) {
                require(args[2] == "1")
                checkSlot()
                // ITelephony.resetIms takes the zero-based slot, not the subscription ID.
                phone.call("resetIms", slot)
                checkSlot()
                println("IMS_RESET OK")
                return
            }
            fun setting(method: String) = try {
                phone.call(method, sub) as? Boolean
            } catch (_: ReflectiveOperationException) {
                null
            }
            fun inspect(): Snapshot {
                checkSlot()
                val snapshot = Snapshot(
                    setting("isAdvancedCallingSettingEnabled"),
                    setting("isVoWiFiSettingEnabled"),
                    setting("isImsRegistered"),
                    if (args.size == 2 || details) phone.available(sub, 0) else null,
                    if (args.size == 2 || details) phone.available(sub, 1) else null,
                    // ImsRegistrationImplBase.REGISTRATION_TECH_NR (2 is cross-SIM).
                    if (args.size == 2 || details) phone.available(sub, 3) else null,
                )
                checkSlot()
                return snapshot
            }
            val initial = inspect()
            if (args.size == 2 || details) {
                var report = initial
                if (details) {
                    // Optional per-subscription getters from AOSP ITelephony.aidl.
                    fun mode(name: String): String = try {
                        (phone.call(name, sub) as? Int)?.takeIf { it in 0..2 }?.toString() ?: "?"
                    } catch (_: ReflectiveOperationException) {
                        "?"
                    } catch (_: SecurityException) {
                        "?"
                    }
                    val home = mode("getVoWiFiModeSetting")
                    val roaming = mode("getVoWiFiRoamingModeSetting")
                    // Read optional services on the same connection and only on a
                    // single confirmed transport. Discard readings across a handover.
                    val tech = initial.serviceTech()
                    if (tech != null) {
                        val video = phone.available(sub, tech, MmTelCapabilities.CAPABILITY_TYPE_VIDEO)
                        val sms = phone.available(sub, tech, MmTelCapabilities.CAPABILITY_TYPE_SMS)
                        val registered = setting("isImsRegistered")
                        report = initial.afterServices(registered, if (registered == true) phone.available(sub, tech) else null)
                        fun bit(value: Boolean?) = when (value) { true -> "1"; false -> "0"; null -> "?" }
                        if (report.registered == true) println("CAP1 " + tech + bit(video) + bit(sms))
                    }
                    checkSlot()
                    println("WFC1 $home$roaming")
                }
                println(report.encode())
                if (standalone) finishReadProcess()
                return
            }
            val before = Settings.decode(args[2].toInt())
            val next = Settings.decode(args[3].toInt())
            check(initial.settings == before)
            val lte = when (before.bits xor next.bits) {
                1 -> true
                2 -> false
                else -> error("Single change required")
            }
            checkSlot()
            if (lte) phone.set("setAdvancedCallingSettingEnabled", sub, next.volte)
            else phone.set("setVoWiFiSettingEnabled", sub, next.vowifi)
            // A setter may be a no-op on a carrier-locked device. Never issue it twice.
            for (attempt in 0..8) {
                val current = inspect()
                if (current.settings == next || current.settings != before || attempt == 8) {
                    println(current.encode())
                    return
                }
                Thread.sleep(250)
            }
        } catch (_: Exception) {
            println("SIGNAL1 ERROR")
        }
    }

    private class SystemInterface(service: String, name: String) {
        private val type = Class.forName("com.android.internal.telephony." + name)
        private val api: Any

        init {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, service) as IBinder
            api = checkNotNull(Class.forName(type.name + "\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder))
        }

        fun call(name: String, sub: Int): Any? =
            type.getMethod(name, Integer.TYPE).invoke(api, sub)

        // ITelephony.isAvailable: MMTEL voice = 1, registration tech LTE = 0, IWLAN = 1.
        // Devices can deny this optional read. Never infer service from a preference.
        fun available(sub: Int, technology: Int, capability: Int = MmTelCapabilities.CAPABILITY_TYPE_VOICE): Boolean? = try {
            type.getMethod("isAvailable", Integer.TYPE, Integer.TYPE, Integer.TYPE)
                .invoke(api, sub, capability, technology) as? Boolean
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: SecurityException) {
            null
        }

        fun set(name: String, sub: Int, enabled: Boolean) {
            type.getMethod(name, Integer.TYPE, java.lang.Boolean.TYPE).invoke(api, sub, enabled)
        }
    }
}
