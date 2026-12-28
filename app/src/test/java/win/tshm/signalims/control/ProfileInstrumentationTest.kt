package win.tshm.signalims.control

import android.app.UiAutomation
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class ProfileInstrumentationTest {
    private val connecting = "Cannot call disconnect() while connecting UiAutomation@123"

    @Test fun independentAutomationReleasesServiceDuringCleanup() {
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        val other = thread {
            busy.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(busy.await(2, TimeUnit.SECONDS))
            var calls = 0
            val signals = mutableListOf<String>()
            val delivered = runInstrumentationOnce({
                calls++
                check(!other.isAlive) { "UiAutomationService already registered!" }
                "OBSERVED"
            }, pause = {
                release.countDown()
                other.join(2000)
            }) { signal ->
                signals.add(signal)
                if (other.isAlive) error(connecting)
            }
            assertTrue(delivered)
            assertEquals(1, calls)
            assertEquals(listOf("ERROR", "UNAVAILABLE"), signals)
        } finally {
            release.countDown()
            other.join(2000)
        }
    }

    @Test fun persistentDisconnectFailureStopsWithoutReplayingSubmission() {
        var writes = 0
        var waited = 0L
        val signals = mutableListOf<String>()
        val delivered = runInstrumentationOnce({ writes++; "SUBMITTED" }, { waited += it }) {
            signals.add(it)
            error(connecting)
        }
        assertFalse(delivered)
        assertEquals(1, writes)
        assertEquals(200L, waited)
        assertEquals(listOf("SUBMITTED", "UNAVAILABLE", "UNAVAILABLE"), signals)
    }

    @Test fun unrelatedCompletionFailureMayAlreadyHaveDeliveredAndIsNeverRetried() {
        var calls = 0
        assertFalse(runInstrumentationOnce({ "SUBMITTED" }, { fail() }) {
            calls++
            error("unknown result")
        })
        assertEquals(1, calls)
    }

    @Test fun normalAndRejectedRequestsKeepTheirSignals() {
        val signals = mutableListOf<String>()
        for (signal in listOf("SUBMITTED", "OBSERVED", "PROBE_WAIT", "UNAVAILABLE")) {
            assertTrue(runInstrumentationOnce({ signal }) { signals.add(it) })
        }
        assertTrue(runInstrumentationOnce({ throw SecurityException() }) { signals.add(it) })
        assertEquals(listOf("SUBMITTED", "OBSERVED", "PROBE_WAIT", "UNAVAILABLE", "DENIED"), signals)
    }

    @Test fun allWatchersHaveABoundedWaitAndOneInvocation() {
        val key = UUID.randomUUID().toString()
        val prefix = "/system/bin/timeout 13 /system/bin/am instrument -w --no-restart -e "
        val suffix = " win.tshm.signalims/.control.ProfileInstrumentation"
        assertEquals(prefix + "request $key" + suffix, profileCommand(key))
        assertEquals(prefix.replace("timeout 13", "timeout 4") + "observe $key" + suffix, eventCommand(key))
        assertEquals(prefix + "check read -e probe $key" + suffix, supportCommand(key))
        assertThrows(IllegalArgumentException::class.java) { profileCommand("bad") }
        assertEquals(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES or
            UiAutomation.FLAG_DONT_USE_ACCESSIBILITY, PROFILE_AUTOMATION_FLAGS)
    }
}
