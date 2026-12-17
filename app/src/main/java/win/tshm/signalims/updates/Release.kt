package win.tshm.signalims.updates

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal const val PACKAGE = "win.tshm.signalims"
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).hex()

@ConsistentCopyVisibility
internal data class Release private constructor(
    val code: Int, val version: String, val size: Long, val hash: String
) {
    val filename get() = "signal-ims-$version.apk"
    val line get() = "signal-ims-v1 $code $version $size $hash"

    fun validateArchive(id: String, number: Long, name: String?, installed: Int,
                        currentSigners: List<String>, candidateSigners: List<String>) {
        require(id == PACKAGE && number == code.toLong() && code > installed && name == version)
        // Trust exactly the certificate of this installation. Locally signed
        // builds cannot install an official APK signed by a different key.
        require(currentSigners.size == 1 && currentSigners == candidateSigners)
        require(currentSigners.single().matches(Regex("[a-f0-9]{64}")))
    }

    fun stream(input: InputStream, output: OutputStream?, progress: (Int) -> Unit = {}) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var total = 0L
        var percent = -1
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            require(total <= size)
            digest.update(buffer, 0, read)
            if (output != null) localFile { output.write(buffer, 0, read) }
            val value = (100 * total / size).toInt()
            if (value != percent) {
                percent = value
                progress(value)
            }
        }
        require(total == size && digest.digest().hex() == hash)
    }

    companion object {
        private val schema = Regex("signal-ims-v1 ([1-9][0-9]{0,9}) ([0-9]+[.][0-9]+[.][0-9]+(?:-[a-z0-9.]+)?) ([1-9][0-9]{0,8}) ([a-f0-9]{64})")
        fun parse(text: String): Release {
            require(text.length <= 256)
            val (number, name, bytes, digest) = requireNotNull(schema.matchEntire(text.removeSuffix("\n"))).destructured
            val size = bytes.toLong()
            require(size in 1..100L * 1024 * 1024 && name.length <= 45)
            return Release(number.toInt(), name, size, digest)
        }
    }
}

internal fun mayInstall(selected: Release, ready: Release?, session: Int?, busy: Boolean): Boolean =
    selected == ready && session == null && !busy

internal fun matchingInstall(expected: Int, id: Int, installer: String?, target: String?, committed: Boolean) =
    expected >= 0 && id == expected && installer == PACKAGE && target == PACKAGE && committed
