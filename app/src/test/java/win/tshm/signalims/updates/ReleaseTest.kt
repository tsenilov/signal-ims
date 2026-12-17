package win.tshm.signalims.updates

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

internal class ReleaseTest {
    private val certificate = "a".repeat(64)
    private val payload = ByteArray(150000) { (it % 239).toByte() }
    private val line = "signal-ims-v1 5 0.5.0-alpha ${payload.size} ${payload.sha256()}"
    private val release = Release.parse(line)
    private fun reject(action: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { action() }
    }

    @Test fun buttonInstallsOnlyTheSelectedReleaseOnceWhileIdle() {
        assertTrue(mayInstall(release,release,null,false))
        assertFalse(mayInstall(release,release,16,false))
        assertFalse(mayInstall(release,release,null,true))
        assertFalse(mayInstall(release,null,null,false))
        val newer = Release.parse(line.replace(" 5 0.5.0"," 6 0.5.1"))
        assertFalse(mayInstall(release,newer,null,false))
    }

    @Test fun versionedFilenameMatchesTheTag() {
        assertEquals("signal-ims-0.5.0-alpha.apk",release.filename)
        assertEquals(line,Release.parse(line+"\n").line)
    }

    @Test fun noUrlsExtraLinesUnboundedSizesOrArbitraryNames() {
        for (invalid in listOf(line+"\n"+line, line+"\n\n", line.replace("0.5.0-alpha","../../test"),
            line.replace("0.5.0-alpha","https://other.invalid"), line.replace("150000","0"),
            line.replace("150000","104857601"), line.dropLast(1),line.replace(" 5 "," 0 "),
            line.replace(" 5 "," 9999999999 "), line.replace(" 5 "," 05 "), line+" ".repeat(512))) {
            reject { Release.parse(invalid) }
        }
    }

    @Test fun verifiedPayloadReportsMonotoneProgress() {
        val progress = mutableListOf<Int>()
        val out = ByteArrayOutputStream()
        release.stream(payload.inputStream(),out) { progress.add(it) }
        assertEquals(100,progress.last())
        assertEquals(progress.distinct().sorted(),progress)
        assertArrayEquals(payload,out.toByteArray())
    }

    @Test fun rejectsTruncatedAppendedOrChangedBytes() {
        for (bad in listOf(payload.copyOf(90000),payload+42.toByte(),payload.copyOf().apply { set(5000,3) })) {
            reject { release.stream(bad.inputStream(),null) }
        }
    }

    private fun validate(id: String = PACKAGE, code: Long = 5, name: String? = "0.5.0-alpha", installed: Int = 4,
                         signer: List<String> = listOf(certificate), current: List<String> = listOf(certificate)) =
        release.validateArchive(id,code,name,installed,current,signer)

    @Test fun requiresNewerExactVersionAndPackage() {
        validate()
        reject { validate(installed = 5) }
        reject { validate(installed = 6) }
        reject { validate(id = "another.app") }
        reject { validate(name = null) }
        reject { validate(code = 6) }
        reject { validate(name = "0.6.0") }
    }

    @Test fun wrongMissingOrAdditionalSignersAreRejected() {
        reject { validate(signer = emptyList()) }
        reject { validate(signer = listOf(certificate,certificate)) }
        reject { validate(signer = listOf("unsigned")) }
        reject { validate(signer = listOf("b".repeat(64))) }
        reject { validate(signer = emptyList(), current = emptyList()) }
        reject { validate(signer = listOf("other"), current = listOf("other")) }
        reject { validate(current = emptyList()) }
    }

    @Test fun onlyOurPendingCommitBlocksAnotherInstallationAfterRestart() {
        assertTrue(matchingInstall(55,55,PACKAGE,PACKAGE,true))
        assertFalse(matchingInstall(55,55,PACKAGE,PACKAGE,false))
        assertFalse(matchingInstall(55,56,PACKAGE,PACKAGE,true))
        assertFalse(matchingInstall(-1,-1,PACKAGE,PACKAGE,true))
        assertFalse(matchingInstall(55,55,null,PACKAGE,true))
        assertFalse(matchingInstall(55,55,PACKAGE,"other",true))
    }

    @Test fun failedCacheWriteNeverTriggersANetworkRetry() {
        val full = object : java.io.OutputStream() {
            override fun write(b: Int) { throw java.io.IOException("no space") }
        }
        val error = assertThrows(StorageFailure::class.java) {
            release.stream(payload.inputStream(), full)
        }
        assertEquals(CheckResult.STORAGE, checkFailure(error))
        assertFalse(checkFailure(error).retry(0))
    }

    @Test fun brokenNetworkStreamRemainsRetryable() {
        val socket = object : java.io.InputStream() {
            override fun read(): Int = throw java.net.SocketTimeoutException()
        }
        val error = assertThrows(java.net.SocketTimeoutException::class.java) {
            release.stream(socket, ByteArrayOutputStream())
        }
        assertEquals(CheckResult.NETWORK, checkFailure(error))
        assertTrue(checkFailure(error).retry(0))
    }

    @Test fun failedMoveLeavesExistingPackageIntact() {
        val dir = java.nio.file.Files.createTempDirectory("download").toFile()
        try {
            val target = dir.resolve(release.filename)
            target.writeText("previous")
            val missing = dir.resolve("missing.part")
            val error = assertThrows(StorageFailure::class.java) { publishDownload(missing, target) }
            assertFalse(checkFailure(error).retry(0))
            assertEquals("previous", target.readText())
            assertThrows(StorageFailure::class.java) { localFile { throw java.io.SyncFailedException("sync") } }
        } finally { dir.deleteRecursively() }
    }
}
