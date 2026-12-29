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

// /proc/uptime has centisecond precision. Never emit absolute clocks or raw output.
internal fun shellDurations(output: String, elapsed: Long): String? {
    fun row(tag: String, field: String): List<String>? {
        val line = output.lineSequence().map { it.trim() }.singleOrNull { it.startsWith("$tag ") }
        return line?.let { Regex("$tag ($field) ($field)").matchEntire(it)?.groupValues }
    }
    val shell = row("SHELL_SEC", "[0-9]{1,10}[.][0-9]{2}") ?: return null
    val tool = row("TOOL_MS", "[0-9]{1,13}") ?: return null
    val before = shell[1].replace(".", "").toLong() * 10
    val after = shell[2].replace(".", "").toLong() * 10
    val launch = tool[1].toLong() - before
    val work = tool[2].toLong() - tool[1].toLong()
    val exit = after - tool[2].toLong()
    val transport = elapsed - (after - before)
    if (elapsed !in 0..120000L || launch < 0 || work < 0 || exit < -10 || transport < -10) return null
    return "startupShell launchMs=$launch workMs=$work exitMs=${exit.coerceAtLeast(0)} " +
        "transportMs=${transport.coerceAtLeast(0)}"
}

// A successful standalone read has no pending writes or services. Exit only after
// joining both readers and flushing stdout. The caller still checks shell status
// and parses the complete response. Never use on the UI or a mutation path.
internal fun finishReadProcess(): Nothing =
    kotlin.system.exitProcess(readExitStatus(System.out))

internal fun readExitStatus(output: java.io.PrintStream): Int {
    output.flush()
    return if (output.checkError()) 1 else 0
}
