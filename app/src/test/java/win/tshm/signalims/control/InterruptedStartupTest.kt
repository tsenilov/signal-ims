package win.tshm.signalims.control

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class InterruptedStartupTest {
    @Test fun rapidReturnWaitsForCleanupAndClaimsTheReadOnlyOnce() = runBlocking {
        val gate = InterruptedStartup()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val initial = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { release.await() } }
        }
        gate.track(initial)
        gate.pause(false)
        initial.cancel()
        val waiters = List(2) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.resume({ true }) {
                    assertTrue(initial.isCompleted)
                    attempts++
                }
            }
        }
        assertEquals(0, attempts)
        release.complete(Unit)
        waiters.joinAll()
        gate.pause(false)
        gate.resume({ true }) { attempts++ }
        assertEquals(1, attempts)
    }

    @Test fun lockingAgainInvalidatesTheWaitingReturnUntilAnotherResume() = runBlocking {
        val gate = InterruptedStartup()
        val initial = launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        gate.track(initial)
        gate.pause(false)
        initial.cancel()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.resume({ true }) { fail("screen locked again") }
        }
        gate.pause(false)
        waiting.join()
        var attempts = 0
        gate.resume({ true }) { attempts++ }
        assertEquals(1, attempts)
    }

    @Test fun completedConnectedSupersededOrIneligibleReadsCannotReplay() = runBlocking {
        for (case in listOf("manual", "failed", "connected", "network", "permission")) {
            val gate = InterruptedStartup()
            val initial = Job()
            if (case != "manual") gate.track(initial)
            if (case == "failed") initial.complete()
            gate.pause(case == "connected")
            initial.cancel()
            if (case == "network") gate.discard()
            gate.resume({ case != "permission" }) { fail(case) }
            gate.resume({ true }) { fail(case) }
        }
    }
}
