package win.tshm.signalims.control

import java.util.concurrent.FutureTask

// Only the read-only app_process entry point calls this. Each reader checks its
// own slot. Join even on profile errors so a successful voice report survives.
internal fun parallelForeground(
    voice: () -> Unit,
    profile: () -> String,
    emit: (String) -> Unit = { println(it) },
): String {
    val task = FutureTask<Long> {
        val start = monotonicMs()
        voice()
        monotonicMs() - start
    }
    Thread(task, "ims-voice").start()
    val start = monotonicMs()
    try {
        return profile()
    } finally {
        val profileMs = monotonicMs() - start
        val voiceMs = task.get()
        emit("READ_MS $voiceMs $profileMs")
    }
}

// Only numeric durations may enter logcat. Missing timing never invalidates a read.
internal fun foregroundDurations(output: String?): String {
    val row = output?.lineSequence()?.map { it.trim() }?.singleOrNull { it.startsWith("READ_MS ") }
    val fields = row?.let { Regex("READ_MS ([0-9]{1,6}) ([0-9]{1,6})").matchEntire(it)?.groupValues }
    return "voiceMs=${fields?.get(1) ?: -1} profileMs=${fields?.get(2) ?: -1}"
}
