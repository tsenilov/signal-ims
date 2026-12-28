package win.tshm.signalims.control

import java.io.EOFException
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class AccessRecoveryTest {
    private val first = Identity(14, 0, 100, true)
    private val second = Identity(22, 1, 200, false)
    private val ids = listOf(first, second).associateBy { it.subId }
    private val event = LiveIms(first, true, Bearer.WIFI, true, 120L, 7L, elapsed = 45L)

    @Test fun onlyExplicitCertificateErrorsDiagnoseVerificationFailure() {
        assertEquals(AccessFailure.CONNECTION, accessFailure(EOFException()))
        assertEquals(AccessFailure.SECURE_CHANNEL, accessFailure(SSLHandshakeException("connection reset")))
        val failure = IOException(SSLHandshakeException("CERTIFICATE_VERIFY_FAILED"))
        assertEquals(AccessFailure.CERTIFICATE, accessFailure(failure))
        assertThrows(IOException::class.java) {
            runBlocking { readSession(31000, { error("unexpected rediscovery") }) { throw failure } }
        }
    }

    @Test fun cancelledDiscoveryCannotStartAnotherCommand() = runBlocking {
        val ports = mutableListOf<Int>()
        launch {
            readSession(31000, { cancel(); 32000 }) {
                ports += it
                throw java.net.ConnectException()
            }
        }.join()
        assertEquals(listOf(31000), ports)
    }

    @Test fun localFailuresDoNotStartAnotherSearch() {
        for (error in listOf(IllegalStateException(), IOException(), java.io.FileNotFoundException(),
            SSLHandshakeException("connection reset"))) {
            assertSame(error, assertThrows(error.javaClass) {
                runBlocking { readSession<Unit>(31000, { fail("unexpected discovery"); null }) { throw error } }
            })
        }
    }

    @Test fun wrappedTransportFailureCanRecoverOnce() = runBlocking {
        var count = 0
        val port = readSession(31000, { count++; 32000 }) {
            if (it == 31000) throw IOException(java.net.SocketTimeoutException())
            it
        }
        assertEquals(32000, port)
        assertEquals(1, count)
    }

    @Test fun delayedHistoryCannotReplaceNewerVoiceOrCrossSubscriptions() {
        val rows = ids.mapValues { (_, id) -> LineState(id.slot, true, true, false, voiceOrder = 6L) }
        val published = ControlState(connected = true, connectPort = 31000, lines = rows, readingHistory = true)
        val hints = mapOf(first to NetworkFindings(noLteVoice = true, lastLteSuccess = 3L),
            second to NetworkFindings(wifiUnknown = true))
        val merged = published.withHistory(published, ids, hints, mapOf(first to event))
        assertFalse(merged.lines.getValue(14).findings.any)
        assertEquals(3L, merged.lines.getValue(14).findings.lastLteSuccess)
        assertTrue(merged.lines.getValue(22).findings.wifiUnknown)
        val fresh = rows.getValue(14).copy(registered = true, voiceOrder = 8L)
        val next = published.copy(lines = rows + (14 to fresh))
        assertSame(fresh, next.withHistory(published, ids, hints, emptyMap()).lines[14])
        assertEquals(published, published.withHistory(published, ids,
            mapOf(first.copy(carrier = 999) to NetworkFindings(true)), emptyMap()))
    }

    @Test fun delayedResponseUsesBothClocksFromTheCallback() {
        val sample = OfflineReading(first, event.snapshot(0), event.observedAt, event.order, event.elapsed)
        val measured = VoiceStamp(10L, 900L, 800L).measuredVoice(sample)
        assertEquals(event.elapsed, measured.elapsed)
        assertEquals(event.observedAt, measured.at)
        assertEquals(event.order, measured.order)
    }

    @Test fun lostTransportAndExplicitRefusalAreDifferentFromNegativeRegistration() {
        assertEquals(DiagnosticIssue.NO_RESPONSE, diagnosticReadIssue(EOFException(), false))
        assertEquals(DiagnosticIssue.NO_RESPONSE, diagnosticReadIssue(IOException(java.net.SocketTimeoutException()), false))
        assertEquals(DiagnosticIssue.NO_RESPONSE, diagnosticReadIssue(java.net.SocketException(), true))
        assertEquals(DiagnosticIssue.ACCESS, diagnosticReadIssue(java.net.ConnectException(), false))
        assertEquals(DiagnosticIssue.ACCESS, diagnosticReadIssue(SecurityException(), true))
        val unavailable = assertThrows(ControlError::class.java) { Snapshot.parse("SIGNAL1 ERROR") }
        assertEquals(DiagnosticIssue.ACCESS, diagnosticReadIssue(unavailable, true))
        val truncated = assertThrows(ControlError::class.java) { Snapshot.parse("SIGNAL1 1") }
        assertEquals(DiagnosticIssue.NO_RESPONSE, diagnosticReadIssue(truncated, true))
        assertEquals(false, Snapshot.parse("SIGNAL1 11000").registered)
    }

    @Test fun cancelledDelayedOrSwitchedReadCannotReplaceTheLastVerifiedTime() {
        val row = LineState(first.slot, true, true, true, wifiVoice = true,
            checkedAt = 1234L, voiceElapsed = 300L, voiceOrder = 7L, confirmedPolicy = 3)
        val before = ControlState(connected = true, connectPort = 31234,
            lines = mapOf(first.subId to row, second.subId to row.copy(slot = second.slot)))
        val waiting = before.invalidateDiagnosis(first)
        assertEquals(1234L, waiting.lines.getValue(first.subId).checkedAt)
        assertNull(waiting.cachedDiagnosis(first, first, null, 301L))
        assertNotNull(waiting.cachedDiagnosis(second, second, null, 301L))
        val job = kotlinx.coroutines.Job()
        job.checkDiagnosis(100L, 101L, true)
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            job.checkDiagnosis(100L, 100L + DIAGNOSIS_TIMEOUT_MS, true)
        }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            job.checkDiagnosis(100L, 102L, false)
        }
        job.cancel()
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            job.checkDiagnosis(100L, 103L, true)
        }
    }

    @Test fun foregroundReadKeepsTheTwoReportsIndependent() {
        val base = "b".repeat(64)
        val firstOutput = "SIGNAL2 111010\nCAP1 101\nWFC1 12\nPROFILE1 FOREIGN"
        val secondOutput = "SIGNAL1 ERROR\nPROFILE1 0 $base"
        val (voice, modes, sample) = parseDetails(firstOutput, first, 9L)
        assertEquals(2, voice.confirmedVoice)
        assertEquals(CallingModes(1, 2), modes)
        assertEquals(first, sample?.id)
        assertEquals(true, sample?.sms)
        assertThrows(ExternalProfile::class.java) { Check.parse(firstOutput) }
        assertThrows(ControlError::class.java) { parseDetails(secondOutput, second, 10L) }
        assertEquals(Check(null, base), Check.parse(secondOutput))
        assertThrows(ControlError::class.java) { parseDetails("$firstOutput\n$secondOutput", first, 9L) }
    }
}
