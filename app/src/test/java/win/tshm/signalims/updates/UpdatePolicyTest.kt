package win.tshm.signalims.updates

import org.junit.Assert.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import javax.net.ssl.SSLException

class UpdatePolicyTest {
    @Test fun managedUpdatesAvoidRedundantBackgroundDownloads() {
        assertFalse(defaultAutoDownload("family.pixel"))
        assertTrue(defaultAutoDownload(null))
        assertTrue(defaultAutoDownload("com.android.packageinstaller"))
    }

    @Test fun manualReadDefersOnlyTheRemainingTime() {
        val hour = 3600000L
        val initial = UpdateState(last = hour, hours = 6)
        assertEquals(7 * hour, initial.nextCheck(2 * hour))
        val checked = initial.copy(last = 2 * hour, attempted = 2 * hour)
        assertEquals(8 * hour, checked.nextCheck(7 * hour))
        assertEquals(8 * hour, checked.nextCheck(8 * hour))
        assertTrue(checked.due(8 * hour))
        assertNull(checked.copy(automatic = false).nextCheck(8 * hour))
    }

    @Test fun clockRollbackAndIntervalChangesCannotStarveChecks() {
        val hour = 3600000L
        val settings = UpdateState(last = 30 * hour, attempted = 31 * hour, hours = 12)
        assertEquals(43 * hour, settings.nextCheck(32 * hour))
        assertEquals(32 * hour, settings.copy(last = 90 * hour).nextCheck(32 * hour))
        assertEquals(37 * hour, settings.copy(hours = 6).nextCheck(32 * hour))
        assertEquals(55 * hour, settings.copy(hours = 24).nextCheck(32 * hour))
    }

    @Test fun automaticChecksRespectSavedIntervalAndManualMode() {
        val hour = 3600000L
        for (h in listOf(6L, 12L, 24L)) {
            assertEquals(h, intervalHours(h))
            val state = UpdateState(hours = h, last = 100L, attempted = 400L)
            assertFalse(state.due(399 + hour * h))
            assertTrue(state.due(400 + hour * h))
            assertFalse(state.copy(automatic = false).due(400 + hour * h))
        }
        assertEquals(6L, intervalHours(-9L))
        assertTrue(UpdateState().due(0))
    }

    private fun release(code: Int, hash: String = "a") =
        Release.parse("signal-ims-v1 $code 1.0.$code 100 " + hash.repeat(64))

    @Test fun checkOnOpeningRespectsManualModeCooldownAndReadyFile() {
        val state = UpdateState(attempted = 10L)
        assertTrue(state.checkOnOpen(60_010))
        assertTrue(state.checkOnOpen(9))
        assertFalse(state.checkOnOpen(60_009))
        assertFalse(state.copy(automatic = false).checkOnOpen(99_000))
        assertFalse(state.copy(session = 42).checkOnOpen(99_000))
        assertFalse(state.copy(ready = release(5)).checkOnOpen(99_000))
        assertFalse(state.copy(busy = true).checkOnOpen(99_000))
    }

    @Test fun waitsForRadioAndCommitsOnlyOnce() = runBlocking {
        val lock = Mutex(locked = true)
        val steps = mutableListOf<String>()
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            awaitRadio(lock, onWaiting = { steps.add("wait") }) {
                assertTrue(lock.isLocked)
                steps.add("commit")
            }
        }
        assertEquals(listOf("wait"), steps)
        lock.unlock()
        assertTrue(task.await())
        assertEquals(listOf("wait", "commit"), steps)
        assertFalse(lock.isLocked)
    }

    @Test fun leavingWhileRadioBusyNeverInstallsOnResume() = runBlocking {
        val lock = Mutex(locked = true)
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitRadio(lock, onWaiting = {}) { fail("unexpected commit") }
        }
        task.cancelAndJoin()
        assertTrue(lock.isLocked)
        lock.unlock()
        assertTrue(awaitRadio(lock, onWaiting = { fail("unexpected wait") }) {})
        assertFalse(lock.isLocked)
    }

    @Test fun timedOutOrFailedCommitDoesNotOwnRadio() = runBlocking {
        val lock = Mutex(locked = true)
        assertFalse(awaitRadio(lock, timeoutMillis = 5, onWaiting = {}) { fail("unexpected commit") })
        assertTrue(lock.isLocked)
        lock.unlock()
        try {
            awaitRadio(lock, onWaiting = {}) { throw IOException() }
            fail("expected failed commit")
        } catch (_: IOException) { }
        assertFalse(lock.isLocked)
    }

    @Test fun withdrawalAndSameCodeReplacementInvalidateReady() {
        for (next in listOf(release(1), release(2), release(3, "b"))) {
            for (install in listOf(true, false)) {
                assertThrows(MissingRelease::class.java) {
                    next.validateListing(2, "1.0.2", release(3), install)
                }
            }
        }
    }

    @Test fun neverSilentlySubstituteAnotherUpdate() {
        release(3).validateListing(2, "1.0.2", release(3), true)
        release(4).validateListing(2, "1.0.2", release(3), false)
        assertThrows(MissingRelease::class.java) {
            release(4).validateListing(2, "1.0.2", release(3), true)
        }
    }

    @Test fun installedVersionMustMatch() {
        release(2).validateListing(2, "1.0.2", null, false)
        for (code in 1..2) assertThrows(IllegalArgumentException::class.java) {
            release(code).validateListing(2, "1.0.9", null, false)
        }
    }

    @Test fun onlyTransientFailuresRetryTwice() {
        for (result in listOf(CheckResult.BUSY, checkFailure(NoUpdateNetwork()), checkFailure(IOException()),
            checkFailure(HttpFailure(503)), checkFailure(HttpFailure(429)))) {
            assertTrue(result.retry(0))
            assertTrue(result.retry(1))
            assertFalse(result.retry(2))
        }
        for (error in listOf(SSLException("test"), IllegalArgumentException(), MissingRelease(),
            java.nio.charset.MalformedInputException(1), HttpFailure(403))) {
            assertFalse(checkFailure(error).retry(0))
            assertNotEquals(CheckResult.OK, checkFailure(error))
        }
        assertFalse(CheckResult.OK.retry(0))
    }

    @Test fun migrationOnlyDeletesObsoleteAppPackages() {
        val dir = Files.createTempDirectory("update-test").toFile()
        try {
            val keep = listOf("signal-ims-0.11.2.apk", "other.apk", "signal-ims-notes.txt")
            (keep + "signal-ims-23.apk" + "signal-ims-0.11.0.apk").forEach { dir.resolve(it).createNewFile() }
            repeat(2) { cleanUpdates(dir, keep.first()) }
            assertEquals(keep.toSet(), dir.list()!!.toSet())
        } finally { dir.deleteRecursively() }
    }

    @Test fun resumeNeverCancelsOrStartsAnInstallation() {
        assertTrue(reconcileSession(33, null, { it == 33 }) { fail() })
        assertTrue(reconcileSession(33, 32, { it == 33 }) { fail() })
        assertFalse(reconcileSession(33, 33, { false }) { fail() })
        assertFalse(reconcileSession(-1, -1, { fail(); false }) { fail() })
    }

    @Test fun explicitCancellationAwaitsActualRemoval() {
        val abandoned = mutableListOf<Int>()
        assertTrue(reconcileSession(33, 33, { true }) { abandoned.add(it) })
        assertFalse(reconcileSession(34, 34, { it !in abandoned }) { abandoned.add(it) })
        assertEquals(listOf(33, 34), abandoned)
        assertThrows(SecurityException::class.java) {
            reconcileSession(34, 34, { throw SecurityException() }) { fail() }
        }
    }

    @Test fun neverAbandonAnUncertainSubmission() {
        var count = 0
        submitOnce({ submitted -> submitted(); throw IOException("close") },
            { fail("Already sent") }, { count++ })
        assertEquals(1, count)
        assertThrows(IOException::class.java) {
            submitOnce({ throw IOException("prepare") }, { count++ }, { fail("Never sent") })
        }
        assertEquals(2, count)
        assertThrows(CancellationException::class.java) {
            submitOnce({ submitted -> submitted(); throw CancellationException() },
                { fail("Already sent") }, { count++ })
        }
        assertEquals(3, count)
        submitOnce({ submitted -> submitted() }, { fail() }, { fail() })
    }
}
