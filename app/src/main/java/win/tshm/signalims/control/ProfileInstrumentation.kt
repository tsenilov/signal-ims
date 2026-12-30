package win.tshm.signalims.control

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import java.lang.reflect.InvocationTargetException

// SDK 36 declares an IntDef without flag=true. AOSP UiAutomationManager checks
// these bits independently in suppressingAccessibilityServicesLocked() and
// useAccessibility(). Both are needed to keep TalkBack running and avoid
// connecting to accessibility while another automation client owns it.
@Suppress("WrongConstant")
internal const val PROFILE_AUTOMATION_FLAGS = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES or
    UiAutomation.FLAG_DONT_USE_ACCESSIBILITY

// A failed disconnect can strand the shell watcher before Android sends a result.
// Limit the watcher inside the 15 s ADB timeout, after the 10 s write ticket expires.
internal const val PROFILE_INSTRUMENT = "/system/bin/timeout 13 /system/bin/am instrument -w --no-restart"

internal fun runInstrumentationOnce(
    request: () -> String,
    pause: (Long) -> Unit = { Thread.sleep(it) },
    complete: (String) -> Unit
): Boolean {
    val result = try {
        request()
    } catch (failure: Exception) {
        when ((failure as? InvocationTargetException)?.cause ?: failure) {
            is SecurityException -> "DENIED"
            is NoSuchMethodException -> "UNSUPPORTED"
            else -> "ERROR"
        }
    }

    // Only this disconnect failure is known to precede result delivery.
    // Retry cleanup briefly on the worker, never the request or a success signal.
    repeat(3) { attempt ->
        try {
            complete(if (attempt == 0) result else "UNAVAILABLE")
            return true
        } catch (failure: RuntimeException) {
            if (failure !is IllegalStateException ||
                failure.message?.startsWith("Cannot call disconnect() while connecting") != true ||
                attempt == 2) return false
            try {
                pause(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }
    return false
}

/** Runs against our own package only, from an owner-authorized local shell. */
class ProfileInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        Thread {
            val delivered = runInstrumentationOnce({ runRequest(arguments) }) { result ->
                val ok = result == "SUBMITTED" || result == "OBSERVED" || result.startsWith("PROBE_")
                finish(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                    Bundle().apply { putString("signal", result) })
            }
            if (!delivered) android.util.Log.w("SignalIMS", "Instrumentation completion unconfirmed")
        }.start()
    }

    private fun runRequest(args: Bundle?): String {
        val app = targetContext.applicationContext
        args?.getString("observe")?.let { key ->
            val request = EventRequests.take(key) ?: return "EXPIRED"
            if (!request.current()) return "EXPIRED"
            val ui = getUiAutomation(PROFILE_AUTOMATION_FLAGS)
                ?: return "UNAVAILABLE"
            if (!request.current()) return "EXPIRED"
            // Only the Android callback registration/removal needs this read permission.
            // No privileged identity is held during event delivery.
            ui.adoptShellPermissionIdentity(android.Manifest.permission.READ_PRECISE_PHONE_STATE)
            return try {
                if (request.register { ImsEvents.attach(app, it) }) "OBSERVED" else "UNAVAILABLE"
            } finally {
                ui.dropShellPermissionIdentity()
            }
        }
        val manager = app.getSystemService(CarrierConfigManager::class.java) ?: return "UNSUPPORTED"
        val probe = args?.getString("check") == "read"
        val request = if (probe) null else profileQueue.take(args?.getString("request")) ?: return "EXPIRED"
        // Only use methods exposed by the current runtime. Never change hidden API policy.
        val type = CarrierConfigManager::class.java
        val method = try {
            type.getMethod("overrideConfig", Integer.TYPE, PersistableBundle::class.java, java.lang.Boolean.TYPE)
        } catch (_: NoSuchMethodException) {
            try { type.getMethod("overrideConfig", Integer.TYPE, PersistableBundle::class.java) }
            catch (_: NoSuchMethodException) { null }
        }
        val automation = getUiAutomation(PROFILE_AUTOMATION_FLAGS)
            ?: return "UNAVAILABLE"
        if (probe) {
            val key = args.getString("probe")
            val active = if (key != null) {
                val expected = probeBridge.receive(key) ?: return "PROBE_PROCESS"
                app.activeLines().singleOrNull { it == expected }
            } else {
                // A direct owner-initiated read over USB has no originating UI.
                val requested = args.getString("sub")
                app.activeLines().singleOrNull { requested == null || requested == it.subId.toString() }
            } ?: return "PROBE_AMBIGUOUS"
            val lte = CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL
            val wifi = CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL
            val config = app.appliedConfig(active.subId, lte, wifi) ?: return "PROBE_WAIT"
            val voice = Settings(config.getBoolean(lte), config.getBoolean(wifi)).bits
            val state = try { layers(automation, active.slot) } catch (_: Exception) { return "PROBE_LAYERS" }
            if (active !in app.activeLines()) return "PROBE_AMBIGUOUS"
            val source = if (state.matches("", null)) "CLEAN" else "OCCUPIED"
            return "PROBE_" + (method?.parameterCount ?: 0) + "_" + voice + "_" + source
        }
        if (request == null || method == null || (request.plan.persistent && method.parameterCount != 3))
            return "UNSUPPORTED"
        val id = request.id
        if (id.readbackLine(app.activeLines(), true) != ReadbackLine.CURRENT || !app.idle()) return "STALE"
        val overlay = if (request.remove) null else request.plan.toBundle(request.record.token)
        val state = layers(automation, id.slot)
        @Suppress("DEPRECATION")
        val current = try {
            manager.getConfigForSubId(id.subId) ?: return "STALE"
        } catch (_: SecurityException) { return "DENIED" }
        @Suppress("DEPRECATION")
        if (!CarrierConfigManager.isConfigForIdentifiedCarrier(current) ||
            !request.accepts(ProfileFile(app, id).load(), state, current::carrierValue) ||
            id.readbackLine(app.activeLines(), true) != ReadbackLine.CURRENT || !app.idle()) return "STALE"
        automation.adoptShellPermissionIdentity("android.permission.MODIFY_PHONE_STATE")
        try {
            if (!profileQueue.begin(request)) return "EXPIRED"
            if (method.parameterCount == 3) method.invoke(manager, id.subId, overlay, request.plan.persistent)
            else method.invoke(manager, id.subId, overlay)
        } finally {
            automation.dropShellPermissionIdentity()
        }
        return "SUBMITTED"
    }

    private fun layers(automation: UiAutomation, slot: Int): Layers =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("dumpsys -t 3 carrier_config"))
            .bufferedReader().use { reader ->
                val result = Layers.parse(reader.lineSequence(), slot)
                val discard = CharArray(4096)
                while (reader.read(discard) != -1) { /* avoid retaining unrelated data */ }
                result
            }
}
