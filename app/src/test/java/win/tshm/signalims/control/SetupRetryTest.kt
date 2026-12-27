package win.tshm.signalims.control

import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class SetupRetryTest {
    private val id = Identity(31, 1, 21, true)
    private val now = LocalDateTime.parse("2026-03-10T10:22:05")
    private val registry = """
        line 1 31
        cell 1 31 2026-03-10T10:20:05.301 CONNECTING NONE
        cell 1 31 2026-03-10T10:20:05.470 DISCONNECTED ERROR_UNSPECIFIED
    """.trimIndent()
    private val setup = "setup 31 2026-03-10T10:20:05.469000 ERROR_UNSPECIFIED 10800000"
    private val radio = "retry 03-10 10:20:05.471 ERROR_UNSPECIFIED 10000"

    private fun read(extra: String, records: String = registry) =
        readFindings(listOf(id), { now }) { if ("TelephonyDebugService" in it) "$extra\nsetup-complete" else records }
            .getValue(id).failures

    @Test fun deviceFilterDiscardsUnrelatedRecordsAndPrivateFields() {
        org.junit.Assume.assumeTrue(java.io.File("/bin/sh").canExecute())
        val valid = "  2026-03-10T10:20:05.469000 - onEvaluateDataSetupRetry: " +
            "[DataProfile=[ApnSetting] DEFAULT IMS, 0, null, ims, private, TrafficDescriptor={mDnn=ims}, " +
            "preferred=false], transport=WWAN, cause=ERROR_UNSPECIFIED(0xffff), retryDelayMillis=10800000ms, " +
            "[NetworkRequestList: size=1, leading by [NetworkRequest [ REQUEST id=928, " +
            "Specifier: <TelephonyNetworkSpecifier [mSubId = 31]> Uid: 1001"
        val rows = listOf(valid, valid + " mSubId = 31", valid.replace("= 31", "= 111"),
            valid.replace("WWAN", "WLAN"), valid.replace(", ims,", ", internet,"),
            valid.replace("SetupRetry", "HandoverRetry"), valid.replace("ERROR_UNSPECIFIED", "VENDOR_PRIVATE"),
            valid.replace("size=1", "size=2"))
        val process = ProcessBuilder("/bin/sh", "-c", "dumpsys() { cat; }\n" + setupRetryCommand(listOf(id)))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(rows.joinToString("\n", postfix = "\n")) }
        val filtered = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor())
        assertEquals("$setup\nsetup-complete\n", filtered)
    }

    @Test fun serviceTimeoutWithSuccessfulExitDoesNotMarkDumpComplete() {
        org.junit.Assume.assumeTrue(java.io.File("/bin/sh").canExecute())
        for (error in listOf("*** SERVICE 'activity' DUMP TIMEOUT (2000ms) EXPIRED ***",
            "Failure while dumping the service: timed out")) {
            val process = ProcessBuilder("/bin/sh", "-c", "dumpsys() { cat; return 0; }\n" +
                setupRetryCommand(listOf(id))).redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write("$error\n") }
            assertEquals("", process.inputStream.bufferedReader().use { it.readText() })
            assertEquals(0, process.waitFor())
        }
    }

    @Test fun missingRadioDelayIsRecoveredAndSurvivesJournalEncoding() {
        val event = read(setup).single()
        assertEquals(10_800_000L, event.retryMs)
        assertEquals(event, ImsFailure.decode(event.encode()))
        assertTrue(read(setup, "line 1 31").isEmpty())
    }

    @Test fun rejectsAmbiguityAndMismatchedEvents() {
        for (invalid in listOf(setup.replace("setup 31", "setup 1"), setup.replace("03-10", "03-09"),
            setup.replace(".469000", ".720001"), setup.replace("ERROR_UNSPECIFIED", "USER_AUTHENTICATION"),
            setup.replace("10800000", "604800001"), "$setup\n$setup", "Permission Denial"))
            assertNull(read(invalid).single().retryMs)
        val twice = registry + "\n" + registry.substringAfter("\n").replace(".301", ".490").replace(".470", ".550")
        assertEquals(2, read(setup, twice).count { it.retryMs == null })
        assertNull(read(setup, "$registry\n$radio\n$radio").single().retryMs)
    }

    @Test fun missingDelaysShareOneFilteredReadForBothSubscriptions() {
        val other = id.copy(slot = 0, subId = 12)
        val commands = mutableListOf<String>()
        val result = readFindings(listOf(other, id), { now }) { command ->
            commands.add(command)
            if (commands.size == 1) registry + "\n" + registry.replace("1 31", "0 12")
            else setup + "\n" + setup.replace("setup 31", "setup 12").replace("10800000", "25000") + "\nsetup-complete"
        }
        assertEquals(2, commands.size)
        assertTrue(commands.last().contains("TelephonyDebugService"))
        assertEquals(25_000L, result.getValue(other).failures.single().retryMs)
        assertEquals(10_800_000L, result.getValue(id).failures.single().retryMs)
    }

    @Test fun skipsFallbackForKnownRadioDelayOrHandover() {
        val handover = registry.replace("cell ", "wifi ").replace("CONNECTING", "HANDOVERINPROGRESS")
            .replace("DISCONNECTED", "CONNECTED")
        for (records in listOf("$registry\n$radio", handover)) {
            val result = readFindings(listOf(id), { now }) { command ->
                assertFalse("TelephonyDebugService" in command)
                records
            }
            val event = result.getValue(id).failures.single()
            if (records == handover) assertNull(event.retryMs) else assertEquals(10_000L, event.retryMs)
        }
    }

    @Test fun invalidOrAmbiguousRadioDelayNeverStartsAServiceDump() {
        for (invalid in listOf("$radio\n$radio", radio.replace("10000", "0"),
            radio.replace("10000", "-1"), radio.replace("10000", "604800001"),
            radio.replace("10000", "99999999999999999999"))) {
            val result = readFindings(listOf(id), { now }) { command ->
                assertFalse("TelephonyDebugService" in command)
                "$registry\n$invalid"
            }
            assertNull(result.getValue(id).failures.single().retryMs)
        }
    }

    @Test fun missingOlderDelayCannotForceARefreshForAnAmbiguousLatestAttempt() {
        val latest = registry.substringAfter("\n").replace("10:20:", "10:21:")
        val duplicate = radio.replace("10:20:", "10:21:")
        val other = id.copy(slot = 0, subId = 12)
        val records = "$registry\n$latest\n$duplicate\n$duplicate\n" + registry.replace("1 31", "0 12")
        var calls = 0
        val results = readFindings(listOf(id, other), { now }) {
            if (++calls == 1) records else "$setup\nsetup-complete"
        }
        assertEquals(2, calls)
        assertTrue(results.getValue(other).retryLookupPending)
        val first = results.getValue(id)
        assertNull(first.failures.first().retryMs)
        assertEquals(10_800_000L, first.failures.last().retryMs)
        assertFalse(first.retryLookupPending)
    }

    @Test fun slowPrimaryReadKeepsTheObservationAndSkipsTheServiceDump() {
        for (elapsed in listOf(7_999L, 8_000L, 11_000L)) {
            var calls = 0
            val result = readFindings(listOf(id), { now }, startedAt = 500L, clock = { 500L + elapsed }) { command ->
                if (++calls == 1) registry else {
                    assertTrue("dumpsys -t 2 activity service" in command)
                    "$setup\nsetup-complete"
                }
            }
            val event = result.getValue(id).failures.single()
            assertEquals(SetupCause.ERROR_UNSPECIFIED, event.cause)
            if (elapsed < 8_000L) {
                assertEquals(2, calls)
                assertEquals(10_800_000L, event.retryMs)
            } else {
                assertEquals(1, calls)
                assertNull(event.retryMs)
            }
        }
    }

    @Test fun unavailableServiceDoesNotEraseRegistryFindings() {
        val result = readFindings(listOf(id), { now }) { command ->
            if ("TelephonyDebugService" in command) error("service unavailable")
            registry
        }
        assertNull(result.getValue(id).failures.single().retryMs)
    }

    @Test fun upgradeRestoresOldFailureOnSecondReadWithoutUsingPartialData() {
        val records = registry.replace(".470", ".449531")
        val archived = setup.replace(".469000", ".469417").replace("10800000", "13111000")
        var count = 0
        val restored = readFindings(listOf(id), { now }) {
            when (++count) {
                1 -> records
                2 -> "$setup\n" // incomplete, conflicting delay must be discarded
                else -> "  $archived\r\nsetup-complete\r\n"
            }
        }.getValue(id)
        assertEquals(3, count)
        assertFalse(restored.retryLookupPending)
        assertEquals(13_111_000L, restored.failures.single().retryMs)
    }

    @Test fun missingEstimateCanBypassInitialCacheOnlyOnce() {
        for (initial in listOf(true, false)) {
            var count = 0
            val result = readFindings(listOf(id), { now }, initialScan = initial) {
                if (++count == 1) registry else "setup-complete"
            }.getValue(id)
            assertEquals(2, count)
            assertEquals(initial, result.historyOnly().retryLookupPending)
            assertFalse(result.forCalls(2).retryLookupPending)
            assertNull(result.failures.single().retryMs)
        }
    }

    @Test fun partialDumpCannotOverrunBudgetOrSupplyAnEstimate() {
        var count = 0
        val result = readFindings(listOf(id), { now }, startedAt = 0L,
            clock = { if (count < 2) 7000L else 9000L }) {
            if (++count == 1) registry else setup
        }.getValue(id)
        assertEquals(2, count)
        assertTrue(result.retryLookupPending)
        assertNull(result.failures.single().retryMs)
    }
}
