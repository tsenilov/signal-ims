package win.tshm.signalims.updates

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import javax.net.ssl.SSLException

internal class StorageFailure(cause: Throwable? = null) : IOException(cause)

// Scope this to the file operation itself. A socket and the cache can both
// throw IOException while a single download is being streamed.
internal inline fun <T> localFile(block: () -> T): T = try {
    block()
} catch (e: StorageFailure) {
    throw e
} catch (e: IOException) {
    throw StorageFailure(e)
} catch (e: SecurityException) {
    throw StorageFailure(e)
}

internal fun publishDownload(part: File, target: File) = localFile {
    val directory = target.parentFile ?: throw StorageFailure()
    if (!directory.isDirectory && !directory.mkdirs()) throw StorageFailure()
    if (!part.renameTo(target)) throw StorageFailure()
    cleanUpdates(directory, target.name)
}

internal class NoUpdateNetwork : IOException()
internal class MissingRelease : IOException()
internal class HttpFailure(val status: Int) : IOException()

internal enum class CheckResult {
    OK, BUSY, NETWORK, NO_NETWORK, WITHDRAWN, UNTRUSTED, STORAGE, FAILED;

    fun retry(attempt: Int) = attempt < 2 && this in setOf(BUSY, NETWORK, NO_NETWORK)
}

internal fun checkFailure(error: Exception): CheckResult = when (error) {
    is StorageFailure -> CheckResult.STORAGE
    is NoUpdateNetwork -> CheckResult.NO_NETWORK
    is MissingRelease -> CheckResult.WITHDRAWN
    is SSLException, is java.nio.charset.CharacterCodingException, is IllegalArgumentException -> CheckResult.UNTRUSTED
    is HttpFailure -> if (error.status == 408 || error.status == 429 || error.status in 500..599)
        CheckResult.NETWORK else CheckResult.FAILED
    is IOException -> CheckResult.NETWORK
    else -> CheckResult.FAILED
}

internal fun Release.validateListing(installed: Int, name: String, ready: Release?, installing: Boolean) {
    if (ready != null && ready != this && (installing || code <= ready.code)) throw MissingRelease()
    require(code > installed || (code == installed && version == name))
}

// Earlier versions used the numeric version code as the file name.
internal fun cleanUpdates(dir: File, keep: String?) {
    val owned = Regex("""signal-ims-[0-9]+(?:[.][0-9]+[.][0-9]+(?:-[a-z0-9.]+)?)?[.]apk""")
    dir.listFiles()?.filter { it.isFile && it.name != keep && owned.matches(it.name) }
        ?.forEach { it.delete() }
}

// Opening the panel is an explicit visit. Avoid another download on rotation,
// during a pending install or when the user opted into manual checks only.
internal fun UpdateState.checkOnOpen(now: Long): Boolean =
    automatic && ready == null && session == null && !busy &&
        (attempted <= 0L || now - attempted !in 0L until 60_000L)

// Only acquisition is timed. Once Android has accepted the session we must
// never time it out, abandon it or retry the same commit.
internal suspend fun awaitRadio(
    mutex: kotlinx.coroutines.sync.Mutex,
    timeoutMillis: Long = 15_000L,
    onWaiting: () -> Unit,
    commit: suspend () -> Unit,
): Boolean {
    var acquired = mutex.tryLock()
    try {
        if (!acquired) {
            onWaiting()
            kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) {
                mutex.lock()
                acquired = true
            } ?: return false
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        commit()
        return true
    } finally {
        if (acquired) mutex.unlock()
    }
}

// The active predicate must match the recorded id, installer and target.
// Never infer that Android has finished just because abandonSession returned.
internal fun reconcileSession(id: Int, cancelId: Int?,
                              active: (Int) -> Boolean, abandon: (Int) -> Unit): Boolean {
    if (id < 0 || !active(id)) return false
    if (cancelId != id) return true
    abandon(id)
    return active(id)
}

/** Once commit is attempted, only the installer can tell us its outcome.
 * A transport or close error must never cause a second submission. */
internal inline fun submitOnce(prepareAndSubmit: (() -> Unit) -> Unit,
                               rollbackPreparation: () -> Unit,
                               uncertain: () -> Unit) {
    var submitted = false
    try {
        prepareAndSubmit { submitted = true }
    } catch (error: Exception) {
        if (!submitted) {
            rollbackPreparation()
            throw error
        }
        uncertain()
        if (error is kotlinx.coroutines.CancellationException) throw error
    }
}
