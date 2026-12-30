package win.tshm.signalims.control

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings.Global
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal enum class BootState { RECEIVED, STARTED, WAITING, SEARCHING, WRITTEN, SETTLING, IMS_UNKNOWN, UNREGISTERED, VOICE_UNCONFIRMED, VOICE_READY, CHECKED, RETRY, FINISHED }

// Attempts start at one. With no receiver timestamp (e.g. after an upgrade),
// leave the offset unknown instead of reporting time since device startup.
internal data class BootEvent(
    val attempt: Int, val delayMs: Long?, val state: BootState, val reason: NoticeKind? = null,
) {
    fun encode() = "$attempt|${delayMs ?: ""}|${state.name}|${reason?.name.orEmpty()}"

    companion object {
        fun decode(raw: String): BootEvent? {
            val fields = raw.split('|')
            if (fields.size != 4) return null
            val attempt = fields[0].toIntOrNull() ?: return null
            val delay = if (fields[1].isEmpty()) null else fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val state = BootState.entries.find { it.name == fields[2] } ?: return null
            val reason = if (fields[3].isEmpty()) null else NoticeKind.entries.find { it.name == fields[3] } ?: return null
            if (state == BootState.RECEIVED) {
                if (attempt != 0 || delay != 0L) return null
            } else if (attempt <= 0) return null
            if (state == BootState.WAITING && reason == null) return null
            if (reason != null && state != BootState.WAITING && state != BootState.RETRY && state != BootState.FINISHED)
                return null
            return BootEvent(attempt, delay, state, reason)
        }
    }
}

private const val EVENT_LIMIT = 48
private val memberKey = Regex("ims-[0-9a-f]{64}")
private val traceLock = Any()

// Diagnostics must never change retry decisions or invalidate a completed write.
private inline fun <T> diagnostic(fallback: T, read: () -> T): T = try { read() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { fallback }

private fun SharedPreferences.history(member: String) = getString(member, null).orEmpty()
    .lineSequence().mapNotNull(BootEvent::decode).toList()

internal class BootTrace(private val app: Context, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val prefs get() = app.getSharedPreferences("boot_trace_v1", Context.MODE_PRIVATE)
    private fun boot() = Global.getInt(app.contentResolver, Global.BOOT_COUNT, -1)

    fun received(generation: Int, members: Set<String>) = append(generation, members, receiver = true) { _, _ ->
        BootEvent(0, 0L, BootState.RECEIVED)
    }

    fun start(generation: Int, runAttemptCount: Int, members: Set<String>): Attempt {
        val number = runAttemptCount + 1
        append(generation, members) { _, delay -> BootEvent(number, delay, BootState.STARTED) }
        return Attempt(generation, number)
    }

    // Recover a missing terminal event from the durable per-line marker.
    // No fresh attempt is created, and no setting is written by this method.
    fun reconcile(generation: Int, marked: Map<String, NoticeKind>) = diagnostic(Unit) {
        synchronized(traceLock) {
            if (boot() != generation || prefs.getInt("boot", -1) != generation) return@synchronized
            for ((member, outcome) in marked) {
                val last = prefs.history(member).lastOrNull() ?: continue
                if (last.state in setOf(BootState.RECEIVED, BootState.RETRY, BootState.FINISHED)) continue
                Attempt(generation, last.attempt).finish(false, mapOf(member to outcome), emptySet())
            }
        }
    }

    internal inner class Attempt(private val generation: Int, private val number: Int) {
        fun waiting(member: String, reason: NoticeKind) = append(generation, setOf(member)) { _, delay ->
            BootEvent(number, delay, BootState.WAITING, reason)
        }

        private fun phase(member: String, state: BootState) = append(generation, setOf(member)) { _, delay ->
            BootEvent(number, delay, state)
        }

        fun searching(member: String) = phase(member, BootState.SEARCHING)
        fun settling(member: String) = phase(member, BootState.SETTLING)
        fun voiceReady(member: String) = phase(member, BootState.VOICE_READY)
        fun observedVoice(member: String, sample: Snapshot) {
            when {
                sample.confirmedVoice != 0 -> voiceReady(member)
                sample.registered == false -> phase(member, BootState.UNREGISTERED)
                sample.registered == true -> phase(member, BootState.VOICE_UNCONFIRMED)
                else -> phase(member, BootState.IMS_UNKNOWN)
            }
        }
        fun checked(member: String) = phase(member, BootState.CHECKED)

        fun written(member: String) = append(generation, setOf(member)) { _, delay ->
            BootEvent(number, delay, BootState.WRITTEN)
        }

        fun finish(retry: Boolean, results: Map<String, NoticeKind>, retryMembers: Set<String>) {
            append(generation, results.keys + retryMembers) { member, delay ->
                val state = if (retry && member in retryMembers) BootState.RETRY else BootState.FINISHED
                BootEvent(number, delay, state, results[member])
            }
        }
    }

    private fun append(generation: Int, members: Set<String>, receiver: Boolean = false,
                       event: (String, Long?) -> BootEvent) = diagnostic(Unit) {
        synchronized(traceLock) {
            if (generation < 0 || boot() != generation) return@synchronized
            val store = prefs
            val sameBoot = store.getInt("boot", -1) == generation
            val origin = if (sameBoot) store.getLong("origin", -1) else -1
            if (receiver && origin >= 0) return@synchronized
            val elapsed = now()
            val delay = if (origin in 0..elapsed) elapsed - origin else null
            val editor = store.edit()
            if (!sameBoot) editor.clear().putInt("boot", generation)
            if (receiver) editor.putLong("origin", elapsed)
            for (member in members) {
                if (!memberKey.matches(member)) continue
                val history = if (sameBoot) store.history(member) else emptyList()
                val next = event(member, delay)
                val previous = history.lastOrNull()
                if (next.state in setOf(BootState.WAITING, BootState.SEARCHING) &&
                    previous?.copy(delayMs = delay) == next) continue
                // A later poll must not replace the first confirmation time on this SIM.
                if (next.state in setOf(BootState.VOICE_READY, BootState.CHECKED) &&
                    history.any { it.attempt == next.attempt && it.state == next.state }) continue
                val bounded = (history + next).takeLast(EVENT_LIMIT)
                editor.putString(member, bounded.joinToString("\n") { it.encode() })
            }
            editor.apply()
        }
    }

    fun events(id: Identity): Flow<List<BootEvent>> {
        val member = id.fileName
        return callbackFlow<Unit> {
            val store = diagnostic<SharedPreferences?>(null) { prefs }
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == member || key == "boot") trySend(Unit)
            }
            store?.registerOnSharedPreferenceChangeListener(listener)
            trySend(Unit)
            awaitClose { store?.unregisterOnSharedPreferenceChangeListener(listener) }
        }.conflate().map {
            diagnostic(emptyList()) {
                synchronized(traceLock) {
                    val generation = boot()
                    if (generation >= 0 && prefs.getInt("boot", -1) == generation) prefs.history(member)
                    else emptyList()
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }
}
