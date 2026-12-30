package win.tshm.signalims.control

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ForegroundReadTest {
    @Test fun readersOverlapAndBothFinishBeforeReturning() {
        val voiceStarted = CountDownLatch(1)
        val profileStarted = CountDownLatch(1)
        val rows = mutableListOf<String>()
        val result = parallelForeground(
            voice = {
                voiceStarted.countDown()
                check(profileStarted.await(5, TimeUnit.SECONDS))
                rows.add("SIGNAL2 110000")
            },
            profile = {
                profileStarted.countDown()
                check(voiceStarted.await(5, TimeUnit.SECONDS))
                "0 " + "a".repeat(64)
            },
            emit = { rows.add(it) },
        )
        val output = (rows + "PROFILE1 $result").joinToString("\n")
        assertEquals(false, Snapshot.parse(output).registered)
        assertEquals("a".repeat(64), Check.parse(output).base)
        assertTrue(foregroundDurations(output).matches(Regex("voiceMs=[0-9]+ profileMs=[0-9]+")))
    }

    @Test fun profileFailureStillJoinsVoiceAndRethrowsOriginalError() {
        val release = CountDownLatch(1)
        val rows = mutableListOf<String>()
        val error = IllegalArgumentException()
        val failure = runCatching {
            parallelForeground(
                voice = {
                    check(release.await(5, TimeUnit.SECONDS))
                    rows.add("SIGNAL2 111010")
                },
                profile = { release.countDown(); throw error },
                emit = { rows.add(it) },
            )
        }
        assertSame(error, failure.exceptionOrNull())
        assertEquals(true, Snapshot.parse(rows.joinToString("\n")).wifiVoice)
    }

    @Test fun untrustedTimingIsNeverLoggedVerbatim() {
        for (row in listOf(null, "READ_MS 12 secret", "READ_MS 1 2\nREAD_MS 3 4", "READ_MS 1234567 9"))
            assertEquals("voiceMs=-1 profileMs=-1", foregroundDurations(row))
    }

    @Test fun skipRadioForNormalDisconnectButKeepMobileErrorsAndHandover() {
        val command = networkCommand(Identity(7, 1, -1, false))
        fun run(event: String): String {
            val source = """
                dumpsys() {
                    echo 'Phone Id=1'
                    echo '2026-03-10T00:00:00 - notifyDataConnectionForSubscriber: phoneId=1 subId=7  state: $event'
                }
                logcat() { echo '03-10 00:00:00.001 D/DNC-1 (1): onDataNetworkSetupDataFailed: [DataNetwork: DN-2-C, ims, cause=USER_AUTHENTICATION retryDelayMillis=10ms'; }
                $command
            """.trimIndent()
            val process = ProcessBuilder("sh", "-c", source).redirectErrorStream(true).start()
            val result = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(result, 0, process.waitFor())
            return result
        }
        val lte = "DISCONNECTED, transport: WWAN, network type: LTE, APN Setting: [ApnSetting] x, 0, y, ims, fail cause: "
        val wifi = "CONNECTED, transport: WLAN, APN Setting: [ApnSetting] x, 0, y, ims, fail cause: "
        val dropped = run(lte + "LOST_CONNECTION")
        assertTrue(dropped.contains("DISCONNECTED LOST_CONNECTION"))
        assertFalse(dropped.contains("retry 03-10"))
        assertTrue(run(lte + "USER_AUTHENTICATION").contains("retry 03-10"))
        assertTrue(run(wifi + "ERROR_UNSPECIFIED").contains("retry 03-10"))
    }

    @Test fun registryTimeoutAndNonzeroExitCannotLookLikeAnEmptyHistory() {
        val command = networkCommand(Identity(7, 1, -1, false))
        for (error in listOf("return 1", "echo 'DUMP TIMEOUT'", "echo 'Failure while dumping the service:'")) {
            val script = "dumpsys() { echo 'Phone Id=1'; $error; }\n$command"
            val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertNotEquals(output, 0, process.waitFor())
            assertFalse(output.contains("line 1 7"))
        }
    }
}
