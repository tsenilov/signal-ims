package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class ProfileRequestTest {
    private val id = Identity(11, 1, 1, true)
    private val target = Plan.session(3)
    private val token = "b".repeat(32)
    private val base = fingerprint { null }
    private val pending = ProfileRecord(token, base, null, target, true, Settings(true, false))
    private val request = ProfileRequest(id, pending, target, false)
    private val clean = Layers(emptyMap(), emptyMap())
    private val owned = target.values() + (STAMP to token)

    @Test fun requestIsSingleUseAndNeverDeliveredToTheWrongCaller() {
        val q = ProfileQueue()
        q.submit(request) { nonce ->
            assertNull(q.take(null))
            assertNull(q.take("other"))
            assertSame(request, q.take(nonce))
            assertNull(q.take(nonce))
        }
        assertNull(ProfileQueue().take(request.nonce))
    }
    @Test fun transportLossRevokesThePendingTicket() {
        val q = ProfileQueue()
        assertThrows(IllegalStateException::class.java) { q.submit<Unit>(request) { error("lost") } }
        assertNull(q.take(request.nonce))
    }
    @Test fun slowPreflightCannotStartAfterDisconnectOrReuseTicket() {
        val q = ProfileQueue()
        assertThrows(IllegalStateException::class.java) {
            q.submit<Unit>(request) { nonce ->
                assertSame(request,q.take(nonce))
                error("connection lost during inspection")
            }
        }
        assertFalse(q.begin(request))
        assertThrows(IllegalStateException::class.java) { q.submit(request) { } }
    }
    @Test fun timeoutCheckedImmediatelyBeforeMutation() {
        var clock = 5000L
        val q = ProfileQueue { clock }
        q.submit(request) { nonce ->
            assertFalse(q.begin(request))
            assertSame(request,q.take(nonce))
            clock += 10000
            assertFalse(q.begin(request))
        }
    }
    @Test fun watcherTimeoutAfterSubmissionCannotReissueTheWrite() {
        var clock = 0L
        var writes = 0
        val q = ProfileQueue { clock }
        assertThrows(ControlError::class.java) {
            q.submit(request) { nonce ->
                val delivered = runInstrumentationOnce({
                    assertSame(request, q.take(nonce))
                    assertTrue(q.begin(request))
                    writes++
                    "SUBMITTED"
                }, { clock += it }) {
                    error("Cannot call disconnect() while connecting UiAutomation")
                }
                assertFalse(delivered)
                clock = 13_000L
                checkInstrumentation("")
            }
        }
        assertEquals(1, writes)
        assertFalse(q.begin(request))
        assertNull(q.take(request.nonce))
        assertThrows(IllegalStateException::class.java) { q.submit(request) { fail() } }
    }
    @Test fun onlyOneMatchingWriteMayStart() {
        val q = ProfileQueue()
        val other = ProfileRequest(id,pending,target,false)
        q.submit(request) { nonce ->
            assertSame(request,q.take(nonce))
            assertFalse(q.begin(other))
            assertTrue(q.begin(request))
            assertFalse(q.begin(request))
        }
    }

    @Test fun lostOrUnrelatedReplyNeverConfirmsAWrite() {
        val ok = "INSTRUMENTATION_RESULT: signal=SUBMITTED\nINSTRUMENTATION_CODE: -1"
        val queue = ProfileQueue()
        val missing = assertThrows(ControlError::class.java) { queue.write(request) { ok } }
        assertEquals(NoticeKind.WRITE_ERROR, missing.kind)
        val unavailable = "INSTRUMENTATION_RESULT: signal=UNAVAILABLE\nINSTRUMENTATION_CODE: 0"
        for (reply in listOf(null, "", unavailable, "$ok\n$ok", "$ok\nINSTRUMENTATION_ABORTED")) {
            val attempt = ProfileRequest(id, pending, target, false)
            var writes = 0
            val failure = assertThrows(ControlError::class.java) {
                queue.write(attempt) { key ->
                    assertTrue(queue.begin(requireNotNull(queue.take(key))))
                    writes++
                    reply
                }
            }
            assertEquals(NoticeKind.WRITE_ERROR, failure.kind)
            assertEquals(1, writes)
            assertFalse(queue.begin(attempt))
        }
        val confirmed = ProfileRequest(id, pending, target, false)
        queue.write(confirmed) { key ->
            assertTrue(queue.begin(requireNotNull(queue.take(key))))
            ok
        }
    }

    @Test fun concurrentUiReadWhileCompletingCannotClaimOrReplayAWrite() {
        val queue = ProfileQueue()
        val submitted = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val writes = AtomicInteger()
        val task = FutureTask {
            assertThrows(ControlError::class.java) {
                queue.write(request) { key ->
                    val claimed = requireNotNull(queue.take(key))
                    val delivered = runInstrumentationOnce({
                        assertTrue(queue.begin(claimed))
                        writes.incrementAndGet()
                        "SUBMITTED"
                    }, pause = {
                        submitted.countDown()
                        assertTrue(finish.await(5, TimeUnit.SECONDS))
                    }) { error("Cannot call disconnect() while connecting UiAutomation") }
                    assertFalse(delivered)
                    throw java.net.SocketTimeoutException()
                }
            }.kind
        }
        val worker = thread { task.run() }
        try {
            assertTrue(submitted.await(5, TimeUnit.SECONDS))
            EventRequests.submit(listOf(id)) { key ->
                assertNull(queue.take(key))
                assertNull(EventRequests.take(request.nonce))
                assertNotNull(EventRequests.take(key))
                assertFalse(queue.begin(request))
                assertThrows(IllegalStateException::class.java) {
                    queue.write(ProfileRequest(id, pending, target, false)) { fail(); null }
                }
            }
        } finally {
            finish.countDown()
            worker.join(5000L)
        }
        assertEquals(NoticeKind.WRITE_ERROR, task.get(5, TimeUnit.SECONDS))
        assertThrows(IllegalStateException::class.java) { queue.write(request) { fail(); null } }
        assertEquals(1, writes.get())
    }
    @Test fun refusesForeignOverlayAndChangedJournalOrBaseline() {
        assertTrue(request.accepts(pending,clean) { null })
        assertFalse(request.accepts(null,clean) { null })
        assertFalse(request.accepts(pending,clean) { "true" })
        assertFalse(request.accepts(pending,clean) { if (it == STAMP) token else null })
        assertFalse(request.accepts(pending,Layers(emptyMap(),target.values())) { null })
        assertFalse(request.accepts(pending,Layers(owned,emptyMap())) { null })
        assertThrows(IllegalArgumentException::class.java) { ProfileRequest(id,pending,Plan.session(1),false) }
        assertThrows(IllegalArgumentException::class.java) { ProfileRequest(id,pending,target,true) }
    }
    @Test fun onlyOurExactProfileCanBeCleared() {
        val journal = pending.copy(applied = target, next = null)
        val clear = ProfileRequest(id,journal,target,true)
        assertTrue(clear.accepts(journal,Layers(emptyMap(),owned)) { null })
        assertFalse(clear.accepts(journal,Layers(emptyMap(),owned + ("unknown" to "true"))) { null })
        assertFalse(clear.accepts(journal,Layers(emptyMap(),owned - STAMP)) { null })
        assertEquals(Check(null,base),clear.expected())
    }
    @Test fun changedExtendedBaselineAndCorruptedJournalsAreRejected() {
        val plan = Plan.session(Option.NR_SA.bit or 3)
        val extra = extensionFingerprint { if (it == NR_MODES) "[1, 2]" else null }
        val journal = pending.copy(next = plan, extension = extra)
        val ticket = ProfileRequest(id, journal, plan, false)
        assertTrue(ticket.accepts(journal, clean) { if (it == NR_MODES) "[1, 2]" else null })
        assertFalse(ticket.accepts(journal, clean) { if (it == NR_MODES) "[2]" else null })
        assertFalse(ticket.accepts(journal, clean) { null })
        assertThrows(IllegalArgumentException::class.java) { pending.copy(next = plan) }
        assertEquals(journal, ProfileRecord.parse(journal.encode()))
        assertThrows(IllegalArgumentException::class.java) { ProfileRecord.parse(journal.encode().dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { ProfileRecord.parse(journal.encode().replaceFirst("2 ", "1 ")) }
    }
    @Test fun successfulExitCodeOrReadOnlyProbeNeverProvesAWrite() {
        val ok = "INSTRUMENTATION_RESULT: signal=SUBMITTED\nINSTRUMENTATION_CODE: -1"
        checkInstrumentation(ok)
        for (bad in listOf("", "INSTRUMENTATION_CODE: -1", ok + "\n" + ok, ok.replace("-1","0"),
            ok.replace("SUBMITTED","PROBE_3_3_OCCUPIED"),ok.replace("SUBMITTED","DENIED"),
            "INSTRUMENTATION_FAILED: failed\n" + ok))
            assertThrows(ControlError::class.java) { checkInstrumentation(bad) }
    }

    @Test fun replacementVerifiesNewKeysBeforeClearingWorkingLegacyLayer() {
        val extra = extensionFingerprint { if (it == NR_MODES) "[1, 2]" else null }
        val journal = pending.copy(applied = target, next = Plan.session(Option.NR_SA.bit), extension = extra)
        val clear = ProfileRequest(id, journal, target, true)
        val current = Layers(emptyMap(), owned)
        assertTrue(clear.accepts(journal, current) { if (it == NR_MODES) "[1, 2]" else null })
        assertFalse(clear.accepts(journal, current) { if (it == NR_MODES) "[1]" else null })
        assertFalse(canRemoveForReplacement(target, journal.next, extra, base) { null })
        val undo = journal.copy(next = null)
        assertTrue(ProfileRequest(id, undo, target, true).accepts(undo, current) { null })
        val changed = Check(null, base, changedExtension = "c".repeat(64))
        assertEquals(changed, awaitProfile(Check(null, base), {}, undo) { changed })
        assertThrows(ControlError::class.java) { awaitProfile(Check(null, base), {}, journal) { changed } }
    }
    @Test fun submissionRequiresExactIndependentReadback() {
        var count = 0
        assertEquals(Check(target),awaitProfile(request.expected(), {}) {
            if (++count == 1) Check(null,base) else Check(target)
        })
        assertEquals(2,count)
        assertThrows(ControlError::class.java) {
            awaitProfile(request.expected(), {}) { Check(target,effective = false) }
        }
    }
    @Test fun legacyDenialDoesNotBlockNewWriter() {
        assertNull(visibleFailure(WRITE_DENIED_MESSAGE,37))
        assertEquals(WRITE_DENIED_MESSAGE,visibleFailure(WRITE_DENIED_MESSAGE,33))
        assertEquals("new",visibleFailure("new",37))
    }
}
