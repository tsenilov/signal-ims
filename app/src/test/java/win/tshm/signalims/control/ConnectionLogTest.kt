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

    private val transfer = """
        slot 1
        lte 2
        wifi 1 7 2026-03-09T23:59:59.901 HANDOVERINPROGRESS NONE
        wifi 1 7 2026-03-09T23:59:59.995 CONNECTED ERROR_UNSPECIFIED
        wifi 1 7 2026-03-10T00:00:05 SUSPENDED ERROR_UNSPECIFIED
        wifi 1 7 2026-03-10T00:00:15 CONNECTED ERROR_UNSPECIFIED
        handover 03-10 00:00:00.002 ERROR_UNSPECIFIED 7200000
    """.trimIndent()

    @Test fun failedHandoverReturnsToSourceAndOnlyCountsOnce() {
        val n = read(transfer)
        val f = n.failures.single()
        assertEquals(SetupRoute.WIFI_TO_CELL, f.route)
        assertEquals(7_200_000L, f.retryMs)
        assertEquals(f, ImsFailure.decode(f.encode()))
        assertEquals(f, n.historyOnly().recentLteFailures(ms).single())
        assertTrue(read(transfer + "\ncell 1 7 2026-03-10T00:00:45 CONNECTED NONE").recentLteFailures(ms).isEmpty())
    }

    @Test fun oppositeTransferDoesNotCreateAMobileRejection() {
        val n = read(transfer.replace("wifi 1 7", "cell 1 7"))
        assertTrue(n.recentLteFailures(ms).isEmpty())
        assertEquals(SetupRoute.WIFI, n.failures.single().route)
        assertNull(n.failures.single().retryMs)
    }

    @Test fun staleCodesAndLostSourceAreNotRejections() {
        for (text in listOf(transfer.replace("HANDOVERINPROGRESS", "CONNECTED"),
            transfer.replace("CONNECTED ERROR_UNSPECIFIED", "CONNECTED NONE"),
            transfer.replace("CONNECTED ERROR_UNSPECIFIED", "DISCONNECTED ERROR_UNSPECIFIED"),
            transfer.replace("ERROR_UNSPECIFIED", "LOST_CONNECTION")))
            assertTrue(read(text).failures.isEmpty())
    }

    @Test fun missingOrAmbiguousHandoverDelayStaysUnknown() {
        for (text in listOf(transfer.substringBefore("handover "), transfer.replace("handover ", "retry "),
            transfer.replace("00:00:00.002", "00:00:00.900"),
            transfer + "\nhandover 03-10 00:00:00.003 ERROR_UNSPECIFIED 123"))
            assertNull(read(text).failures.single().retryMs)
        val twin = transfer.substringBefore("wifi 1 7 2026-03-10") +
            "wifi 1 7 2026-03-10T00:00:00 HANDOVERINPROGRESS NONE\n" +
            "wifi 1 7 2026-03-10T00:00:00.025 CONNECTED ERROR_UNSPECIFIED\n" +
            "handover 03-10 00:00:00.002 ERROR_UNSPECIFIED 7200000"
        assertEquals(2, read(twin).failures.count { it.retryMs == null })
    }

    @Test fun oneRegistryReadKeepsSlotsAndRadioDelaysIndependent() {
        val other = Identity(8, 0, -1, false)
        val ids = listOf(other, id)
        val command = networkCommand(ids)
        assertEquals(1, "dumpsys".toRegex().findAll(command).count())
        assertEquals(1, "logcat".toRegex().findAll(command).count())
        assertTrue(command.contains("DRM-1:D") && command.contains("DRM-0:D"))
        val events = transfer.substringAfter("lte 2\n")
        val results = splitFindings(ids, "slot 0\nlte 3\nslot 1\nlte 2\nline 0 8\n" +
            events.replace("wifi 1 7", "wifi 0 8").replace("7200000", "1111") + "\nline 1 7\n" + events, now)
        assertTrue(results.getValue(other).noLteVoice)
        assertTrue(results.getValue(id).lteSupported)
        assertEquals(1111L, results.getValue(other).failures.single().retryMs)
        assertEquals(7200000L, results.getValue(id).failures.single().retryMs)
    }

    private val pixel = """
        wifi 1 11 2026-12-26T20:20:25.126954 SUSPENDED NONE
        wifi 1 11 2026-12-26T20:20:25.189510 HANDOVERINPROGRESS NONE
        wifi 1 11 2026-12-26T20:20:25.249991 SUSPENDED ERROR_UNSPECIFIED
        wifi 1 11 2026-12-26T20:20:26.481297 CONNECTED ERROR_UNSPECIFIED
    """.trimIndent()
    private fun pixelFailures(rows: String) = networkFindings(id.copy(subId = 11), rows,
        LocalDateTime.parse("2026-12-27T13:10")).failures

    @Test fun suspendedHandoverIsConfirmedOnceAtFirstError() {
        val event = pixelFailures(pixel + "\nhandover 12-26 20:20:25.250 ERROR_UNSPECIFIED 7200000").single()
        val at = LocalDateTime.parse("2026-12-26T20:20:25.249").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(ImsFailure(at, SetupRoute.WIFI_TO_CELL, SetupCause.ERROR_UNSPECIFIED, 7200000), event)
        assertNull(pixelFailures(pixel).single().retryMs)
    }

    @Test fun suspensionAloneOrConflictingConfirmationIsNotARejection() {
        for (rows in listOf(pixel.substringBeforeLast("\n"), pixel.replace("ERROR_UNSPECIFIED", "NONE"),
            pixel.replace("CONNECTED ERROR_UNSPECIFIED", "CONNECTED USER_AUTHENTICATION"),
            pixel.replace("CONNECTED ERROR_UNSPECIFIED", "CONNECTED NONE"),
            pixel.replace("20:20:26", "20:24:26"), pixel.replace("26.481297", "25.200"),
            pixel.replace("1 11 2026-12-26T20:20:26", "1 12 2026-12-26T20:20:26")))
            assertTrue(pixelFailures(rows).isEmpty())
    }

    @Test fun failedWifiTransferSurvivesSuspensionAndRecoveryWithoutDoubleCounting() {
        val rows = """
            wifi 1 7 2026-03-10T00:00:31.079462 HANDOVERINPROGRESS NONE
            wifi 1 7 2026-03-10T00:00:31.165744 CONNECTED ERROR_UNSPECIFIED
            wifi 1 7 2026-03-10T00:00:35.853646 SUSPENDED ERROR_UNSPECIFIED
            wifi 1 7 2026-03-10T00:01:51.561100 CONNECTED ERROR_UNSPECIFIED
        """.trimIndent()
        val end = now.plusMinutes(2)
        assertNull(networkFindings(id, rows, end).failures.single().retryMs)
        val enriched = rows + "\nhandover 03-10 00:00:31.167 ERROR_UNSPECIFIED 19685000"
        val failure = networkFindings(id, enriched, end).failures.single()
        assertEquals(SetupRoute.WIFI_TO_CELL, failure.route)
        assertEquals(19685000L, failure.retryMs)
    }
}
