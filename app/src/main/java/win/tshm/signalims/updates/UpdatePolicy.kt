package win.tshm.signalims.updates

import java.io.File
import java.io.IOException
import javax.net.ssl.SSLException

internal class NoWifi : IOException()
internal class MissingRelease : IOException()
internal class HttpFailure(val status: Int) : IOException()

internal enum class CheckResult {
    OK, BUSY, NETWORK, NO_WIFI, WITHDRAWN, UNTRUSTED, FAILED;

    fun retry(attempt: Int) = attempt < 2 && this in setOf(BUSY, NETWORK, NO_WIFI)
}

internal fun checkFailure(error: Exception): CheckResult = when (error) {
    is NoWifi -> CheckResult.NO_WIFI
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

// Old NAS builds named the file after the numeric version code.
internal fun cleanUpdates(dir: File, keep: String?) {
    val owned = Regex("""signal-ims-[0-9]+(?:[.][0-9]+[.][0-9]+(?:-[a-z0-9.]+)?)?[.]apk""")
    dir.listFiles()?.filter { it.isFile && it.name != keep && owned.matches(it.name) }
        ?.forEach { it.delete() }
}
