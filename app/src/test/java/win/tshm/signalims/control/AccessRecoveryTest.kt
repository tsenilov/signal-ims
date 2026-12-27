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
}
