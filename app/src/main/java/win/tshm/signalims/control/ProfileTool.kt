package win.tshm.signalims.control

import android.os.IBinder
import android.os.PersistableBundle
import android.os.Process

/** One bounded operation in a paired local shell. No arbitrary keys, commands, or caller packages. */
object ProfileTool {
    @JvmStatic fun main(args: Array<String>) {
        val entered = android.os.SystemClock.elapsedRealtime()
        var writing = false
        try {
            check(Process.myUid() == 2000 && args.size in 8..9)
            val sub = args[0].toInt()
            val slot = args[1].toInt()
            val token = args[2]
            val base = args[3]
            val first = Plan.decode(args[4].toInt())
            val second = Plan.decode(args[5].toInt())
            val mode = args[6].toInt() // 0 inspect, 1 install on clean, 2 remove exact match, 3 foreground read
            val wanted = Plan.decode(args[7].toInt())
            val extension = args.getOrNull(8)
            require(validExtension(extension, first, second, wanted))
            require(sub in 0 until Int.MAX_VALUE && slot >= 0 && tokenPattern.matches(token))
            require(hashPattern.matches(base) && mode in 0..3)
            val inspectOnly = mode == 0 || mode == FOREGROUND_READ
            require(inspectOnly || android.os.Build.VERSION.SDK_INT < 34)
            if (mode == FOREGROUND_READ) require(wanted == null)
            val service by lazy(LazyThreadSafetyMode.NONE) { CarrierService(sub, slot) }
            @Suppress("DEPRECATION")
            fun inspect(): String {
                val layers = service.layers()
                val config = service.effective()
                if (layers.matches(token, null) && config.carrierValue(STAMP) == null) {
                    val original = fingerprint(config::carrierValue)
                    if (extension != null) {
                        val now = if (extension.hasPlusBase()) snapshotFingerprint(config::carrierValue)
                            else extensionFingerprint(config::carrierValue)
                        if (now != extension) return "CHANGED $original $now"
                    }
                    return "0 $original"
                }
                val match = listOfNotNull(first, second).firstOrNull { layers.matches(token, it) }
                    ?: return "FOREIGN"
                if (mode == 2 && !canRemoveForReplacement(match, second, extension, base, config::carrierValue))
                    return "STALE"
                if (config.carrierValue(STAMP) != token ||
                    !match.values().all { (k,v) -> runCatching { config.carrierValue(k) }.getOrNull() == v })
                    return "INACTIVE " + match.code
                return match.code.toString()
            }
            if (mode == FOREGROUND_READ) {
                val result = parallelForeground(
                    voice = { PhoneTool.main(arrayOf(sub.toString(), slot.toString(), "2")) },
                    profile = ::inspect,
                )
                println("PROFILE1 $result")
                println("TOOL_MS $entered ${android.os.SystemClock.elapsedRealtime()}")
                return
            }
            val initial = inspect()
            if (inspectOnly) {
                println("PROFILE1 $initial")
                return
            }
            require(wanted != null && (wanted == first || wanted == second))
            if (mode == 1) {
                if (initial != "0 $base") {
                    println("PROFILE1 STALE")
                    return
                }
                val bundle = wanted.toBundle(token)
                writing = true
                service.write(bundle, wanted.persistent)
            } else {
                if (initial == "STALE") {
                    println("PROFILE1 STALE")
                    return
                }
                check(initial.removePrefix("INACTIVE ") == wanted.code.toString())
                writing = true
                service.write(null, wanted.persistent)
            }
            writing = false
            // CarrierConfigLoader posts the update to a handler. Only retry reads.
            val expected = if (mode == 1) wanted.code.toString() else "0 $base"
            var unchanged = true
            repeat(12) {
                Thread.sleep(250)
                val observed = inspect()
                if (observed != initial) unchanged = false
                if (observed == expected || (mode == 2 && second == null && observed.startsWith("CHANGED $base "))) {
                    println("PROFILE1 $observed")
                    return
                }
            }
            println(if (unchanged && mode == 1) "PROFILE1 UNCHANGED" else "PROFILE1 MISMATCH")
        } catch (e: Exception) {
            val reason = when (if (e is java.lang.reflect.InvocationTargetException) e.cause else e) {
                is SecurityException -> if (writing) "WRITE_DENIED" else "DENIED"
                is NoSuchMethodException, is ClassNotFoundException -> if (writing) "WRITE_UNSUPPORTED" else "UNSUPPORTED"
                is IllegalArgumentException -> if (writing) "WRITE_REJECTED" else "UNAVAILABLE"
                is LayerError -> "LAYERS"
                else -> if (writing) "WRITE_ERROR" else "UNAVAILABLE"
            }
            println("PROFILE1 $reason")
        }
    }

    private class LayerError : Exception()

    private class CarrierService(private val sub: Int, private val slot: Int) {
        private fun binder(name: String, type: Class<*>): Any {
            val service = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, name) as IBinder
            return checkNotNull(Class.forName(type.name + "\$Stub").getMethod("asInterface", IBinder::class.java)
                .invoke(null, service))
        }
        private val loader = Class.forName("com.android.internal.telephony.ICarrierConfigLoader")
        private val carrier = binder("carrier_config", loader)
        private val subs = Class.forName("com.android.internal.telephony.ISub")
        private val subscription = binder("isub", subs)
        private fun verifySlot() {
            check(subs.getMethod("getSlotIndex", Integer.TYPE).invoke(subscription, sub) == slot)
        }
        fun layers(): Layers {
            verifySlot()
            val process = ProcessBuilder("/system/bin/dumpsys", "-t", "3", "carrier_config").start()
            return try {
                val layers = process.inputStream.bufferedReader().use { reader ->
                    val result = try { Layers.parse(reader.lineSequence(), slot) } catch (_: Exception) { throw LayerError() }
                    // Drain without retaining the telephony logs or cached file names.
                    val buffer = CharArray(4096)
                    while (reader.read(buffer) != -1) { /* discard */ }
                    result
                }
                check(process.waitFor() == 0)
                layers
            } finally { process.destroy() }
        }
        fun effective(): PersistableBundle {
            val result = loader.getMethod("getConfigForSubIdWithFeature", Integer.TYPE,
                String::class.java, String::class.java)
                .invoke(carrier, sub, "com.android.shell", null) as PersistableBundle
            verifySlot()
            check(result.getBoolean("carrier_config_applied_bool", false))
            return result
        }
        fun write(bundle: PersistableBundle?, persistent: Boolean) {
            val method = loader.getMethod("overrideConfig", Integer.TYPE, PersistableBundle::class.java, java.lang.Boolean.TYPE)
            verifySlot()
            method.invoke(carrier, sub, bundle, persistent)
        }
    }
}
