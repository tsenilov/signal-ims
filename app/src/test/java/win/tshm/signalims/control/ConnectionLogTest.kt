package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ConnectionLogTest {
    private val id = Identity(7, 1, 21, true)
    private val now = LocalDateTime.parse("2026-03-10T00:01")
    private val ms = now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val data = """
        slot 0
        lte 3
        slot 1
        lte 2
        legacy 1 7 2026-03-09T23:40:00 CONNECTING NONE
        legacy 1 7 2026-03-09T23:40:01 DISCONNECTED MISSING_UNKNOWN_APN
        cell 1 7 2026-03-09T23:59:01.301 CONNECTING NONE
        cell 1 7 2026-03-09T23:59:01.450 DISCONNECTED ERROR_UNSPECIFIED
        wifi 1 7 2026-03-10T00:00:05 CONNECTING NONE
        wifi 1 7 2026-03-10T00:00:06 CONNECTED NONE
        retry 03-09 23:59:01.470 ERROR_UNSPECIFIED 7200000
    """.trimIndent()
    private fun read(rows: String = data) = networkFindings(id, rows, now)

    @Test fun wifiCanWorkWhileMobileSetupHasFailed() {
        val n = read()
        assertTrue(n.lteSupported)
        assertFalse(n.noLteVoice)
        assertEquals(2, n.failures.size)
        assertEquals(SetupRoute.LEGACY, n.failures.last().route)
        assertEquals(SetupCause.MISSING_UNKNOWN_APN, n.failures.last().cause)
        val f = n.historyOnly().recentLteFailures(ms).single()
        assertEquals(SetupCause.ERROR_UNSPECIFIED, f.cause)
        assertEquals(7_200_000L, f.retryMs)
        assertEquals(f, ImsFailure.decode(f.encode()))
    }

    @Test fun missingOrAmbiguousRetryCannotImplyAWait() {
        for (row in listOf(data.substringBefore("retry"), data.replace("retry 03-09", "retry 03-08"),
            data.replace("7200000", Long.MAX_VALUE.toString()), data + "\nretry 03-09 23:59:01.490 ERROR_UNSPECIFIED 123",
            data.replace("01.470 ERROR_UNSPECIFIED", "01.470 MISSING_UNKNOWN_APN")))
            assertNull(read(row).failures.first().retryMs)
        assertTrue(read("retry 03-09 23:59:01.470 ERROR_UNSPECIFIED 7200000").failures.isEmpty())
    }

    @Test fun normalReleaseOrLostConnectionIsNotSetupFailure() {
        for (code in listOf("NONE", "LOST_CONNECTION", "REGULAR_DEACTIVATION"))
            assertTrue(read(data.replace("ERROR_UNSPECIFIED", code)).recentLteFailures(ms).isEmpty())
        assertTrue(read(data.replace("CONNECTING NONE", "CONNECTED NONE")).failures.isEmpty())
    }

    @Test fun expiredFutureOrForeignEventsDoNotCrossSimBoundaries() {
        assertTrue(networkFindings(id.copy(slot = 0), data, now).failures.isEmpty())
        assertTrue(networkFindings(id.copy(subId = 8), data, now).failures.isEmpty())
        assertTrue(networkFindings(id, data, now.plusDays(1)).failures.isEmpty())
        assertTrue(networkFindings(id, data, now.minusHours(1)).failures.isEmpty())
        assertTrue(read().recentLteFailures(ms + 86_400_000L).isEmpty())
    }

    @Test fun successEndsTheWarningWithoutErasingHistory() {
        val n = read(data + "\ncell 1 7 2026-03-10T00:00:22 CONNECTED NONE")
        assertTrue(n.recentLteFailures(ms).isEmpty())
        assertEquals(2, n.failures.size)
        assertTrue(n.forCalls(2).failures.isEmpty())
    }

    @Test fun onlySafeFieldsSurvive() {
        val f = read(data.replace("ERROR_UNSPECIFIED", "VENDOR_PRIVATE")).failures.first()
        assertEquals(SetupCause.OTHER, f.cause)
        assertFalse(f.encode().contains("PRIVATE"))
        for (bad in listOf("", "0,LTE,OTHER,0", "1,WIFI,OTHER,120", "1,LTE,OTHER,-10", "1,LTE,OTHER,0,x"))
            assertNull(ImsFailure.decode(bad))
    }
}
