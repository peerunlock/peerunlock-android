package org.peerunlock.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.*

class UnlockFlowTest {
    private val server = SavedServer("entry", "Lab", "01".repeat(32), "[::1]:61212")

    @Test fun onlyFreshAwaitingCanOpenAnEntryField() {
        for (status in listOf(RequestStatus.Unavailable, RequestStatus.NotAwaiting)) {
            val flow = UnlockFlow()
            val check = flow.begin(server)!!
            flow.checked(check, status)
            assertSame(UnlockStep.Idle, flow.step)
        }
        val flow = UnlockFlow()
        val first = flow.begin(server)!!
        flow.interrupt()
        val next = flow.begin(server)!!
        flow.checked(first, RequestStatus.Awaiting(ByteArray(16)))
        assertSame(next, flow.step)
    }

    @Test fun fallbackOwnsANewCheckAndCannotReusePreviousAuthorization() = runBlocking {
        val flow = UnlockFlow()
        val checks = mutableListOf<UnlockStep.Checking>()
        var previous: UnlockStep.Prompt? = null
        var sends = 0
        flow.attempts(server, { true }) { check ->
            val manualOnly = check.fallback != null
            checks.add(check)
            assertNull(flow.begin(server))
            assertEquals(checks.size == 2, manualOnly)
            previous?.let { assertNull(flow.take(it)) }
            val id = ByteArray(16) { checks.size.toByte() }
            flow.checked(check, RequestStatus.Awaiting(id))
            val prompt = flow.step as UnlockStep.Prompt
            previous = prompt
            val sending = flow.take(prompt)!!
            val result = sending.deliver(fixture { target, request, _ ->
                assertSame(check.target, target)
                assertArrayEquals(id, request)
                sends++
                if (manualOnly) UnlockOutcome.OBSERVED_UNLOCKED else UnlockOutcome.NEW_REQUEST
            }, byteArrayOf(1))
            assertTrue(flow.finish(sending))
            if (result.native == UnlockOutcome.NEW_REQUEST) ManualFallback.Removed else null
        }
        assertEquals(2, sends)
        assertNotSame(checks.first(), checks.last())
        assertNull(flow.take(previous!!))
    }

    @Test fun removalWarningBelongsOnlyToTheFreshFallbackPrompt() = runBlocking {
        val flow = UnlockFlow()
        for (fresh in listOf(RequestStatus.NotAwaiting, RequestStatus.Unavailable, RequestStatus.Awaiting(ByteArray(16)))) {
            flow.attempts(server, { true }) { check ->
                if (check.fallback == null) {
                    flow.interrupt()
                    ManualFallback.Removed
                } else {
                    flow.checked(check, fresh)
                    val prompt = flow.step as? UnlockStep.Prompt
                    if (fresh is RequestStatus.Awaiting) {
                        val entry = prompt!!.manualEntry(replaces = false, canSave = true)
                        assertEquals("The saved passphrase may be incorrect. It has been removed.", entry.warning)
                        assertTrue(entry.canSave)
                        assertFalse(entry.replaces)
                    } else assertNull(prompt)
                    flow.interrupt()
                    null
                }
            }
            val next = flow.begin(server)!!
            flow.checked(next, RequestStatus.Awaiting(ByteArray(16)))
            assertNull((flow.step as UnlockStep.Prompt).manualEntry(false, true).warning)
            flow.interrupt()
        }
        assertNull(ManualFallback.Manual.warning)
    }

    @Test fun fallbackAdviceEndsWithItsManualEntry() = runBlocking {
        val flow = UnlockFlow()
        for (reason in listOf(ManualFallback.Authentication, ManualFallback.ReadFailed, ManualFallback.Manual)) {
            val check = flow.begin(server, reason)!!
            flow.checked(check, RequestStatus.Awaiting(ByteArray(16)))
            val prompt = flow.step as UnlockStep.Prompt
            val entry = prompt.manualEntry(true, true)
            assertNull(entry.warning)
            assertEquals(reason.notice, entry.notice)
            val sending = flow.take(prompt)!!
            val result = sending.deliver(fixture { _, _, _ -> UnlockOutcome.OBSERVED_UNLOCKED }, byteArrayOf(1))
            assertEquals(UnlockOutcome.OBSERVED_UNLOCKED, result.native)
            flow.finish(sending)
            val next = flow.begin(server)!!
            flow.checked(next, RequestStatus.Awaiting(ByteArray(16)))
            assertNull((flow.step as UnlockStep.Prompt).manualEntry(true, true).notice)
            flow.interrupt()
        }
    }

    @Test fun retainedTargetAndRequestAreConsumedOnce() = runBlocking {
        val flow = UnlockFlow()
        val check = flow.begin(server)!!
        val id = ByteArray(16) { it.toByte() }
        val expected = id.copyOf()
        flow.checked(check, RequestStatus.Awaiting(id))
        id.fill(0)
        val prompt = flow.step as UnlockStep.Prompt
        val sending = flow.take(prompt)!!
        assertNull(flow.take(prompt))
        val bytes = byteArrayOf(1, 2, 3)
        var calls = 0
        val session = fixture { target, request, input ->
            calls++
            assertSame(check.target, target)
            assertEquals(server.target(), target)
            assertArrayEquals(expected, request)
            assertSame(bytes, input)
            UnlockOutcome.NEW_REQUEST
        }
        assertEquals(UnlockOutcome.NEW_REQUEST, sending.deliver(session, bytes).native)
        assertTrue(flow.finish(sending))
        assertFalse(flow.finish(sending))
        assertSame(UnlockStep.Idle, flow.step)
        assertNull(flow.take(prompt))
        assertEquals(1, calls)
    }

    @Test fun retiredPollAndExplicitRefreshCannotInterruptPendingSubmission() = runBlocking {
        val late = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<ServerStatus>()
        var reads = 0
        val checks = StatusChecks(this, read = {
            if (++reads == 1) {
                withContext(NonCancellable) { late.await() }
                ServerStatus.NotAwaiting
            } else resumed.await()
        }, failure = ::statusFailure, elapsed = { 0L })
        checks.reconcile(listOf(server), true, null)
        yield()
        val flow = UnlockFlow()
        val fresh = flow.begin(server)!!
        checks.reconcile(listOf(server), true, server.key)
        checks[server.key]!!.publish(ServerStatus.Awaiting, 0)
        flow.checked(fresh, RequestStatus.Awaiting(ByteArray(16)))
        val prompt = flow.step as UnlockStep.Prompt
        val sending = flow.take(prompt)!!
        val reply = CompletableDeferred<UnlockOutcome>()
        var sends = 0
        val owned = byteArrayOf(1)
        val transaction = async(start = CoroutineStart.UNDISPATCHED) {
            sending.deliver(fixture { _, _, bytes ->
                assertSame(owned, bytes)
                assertEquals(1, bytes.single().toInt())
                sends++
                reply.await()
            }, owned)
        }
        assertArrayEquals(ByteArray(1), owned)
        checks.refreshAll()
        checks.refresh(server.key)
        late.complete(Unit)
        yield()
        assertSame(ServerStatus.Awaiting, checks[server.key]?.latest?.status)
        assertTrue(transaction.isActive)
        assertNull(flow.take(prompt))
        reply.complete(UnlockOutcome.OBSERVED_UNLOCKED)
        assertEquals(UnlockOutcome.OBSERVED_UNLOCKED, transaction.await().native)
        assertTrue(flow.finish(sending))
        assertEquals(1, sends)
        checks.reconcile(listOf(server), true, null)
        yield()
        val row = checks[server.key]!!
        assertEquals(CheckedStatus(ServerStatus.Awaiting, 0), row.latest)
        assertNull(row.awaitingPeriod)
        assertEquals(2, reads)
        resumed.complete(ServerStatus.Awaiting)
        yield()
        val intent = AwaitingPresentation(row.awaitingPeriod!!)
        var eligible = false
        checks.tap(server, intent) { eligible = true }
        assertTrue(eligible)
        checks.stop()
    }

    @Test fun deliveryStartsInlineAndOnlyResumesOnWorkerAfterWipe() = runBlocking {
        val caller = Thread.currentThread()
        val flow = UnlockFlow()
        val check = flow.begin(server)!!
        val id = ByteArray(16) { 5 }
        flow.checked(check, RequestStatus.Awaiting(id))
        val prompt = flow.step as UnlockStep.Prompt
        val sending = flow.take(prompt)!!
        val bytes = byteArrayOf(1, 2)
        val reply = CompletableDeferred<Unit>()
        var entered = false
        val transaction = async(start = CoroutineStart.UNDISPATCHED) {
            sending.deliver(fixture { target, request, input ->
                assertSame(caller, Thread.currentThread())
                assertSame(check.target, target)
                assertArrayEquals(id, request)
                assertSame(bytes, input)
                assertArrayEquals(byteArrayOf(1, 2), input)
                entered = true
                reply.await()
                assertNotSame(caller, Thread.currentThread())
                UnlockOutcome.DELIVERY_UNCONFIRMED
            }, bytes)
        }
        assertTrue(entered)
        assertArrayEquals(ByteArray(2), bytes)
        flow.interrupt()
        assertNull(flow.take(prompt))
        reply.complete(Unit)
        assertEquals(UNCONFIRMED, transaction.await().detail)
        assertSame(caller, Thread.currentThread())
        assertTrue(flow.finish(sending))
    }

    @Test fun cancellationKeepsTheNativePhaseUntilItsResultArrives() = runBlocking {
        suspend fun afterInterrupt(reply: () -> UnlockOutcome): String {
            val flow = UnlockFlow()
            val check = flow.begin(server)!!
            flow.checked(check, RequestStatus.Awaiting(ByteArray(16)))
            val sending = flow.take(flow.step as UnlockStep.Prompt)!!
            val releaseReply = CompletableDeferred<Unit>()
            val transaction = async(start = CoroutineStart.UNDISPATCHED) {
                sending.deliver(fixture { _, _, _ -> releaseReply.await(); reply() }, byteArrayOf(1))
            }
            assertFalse(transaction.isCompleted)
            flow.interrupt()
            assertSame(sending, flow.step)
            assertNull(flow.begin(server))
            releaseReply.complete(Unit)
            val result = transaction.await()
            assertTrue(flow.finish(sending))
            return result.detail
        }
        assertTrue(afterInterrupt { throw ClientException.Cancelled("test") }.contains("not submitted"))
        assertEquals(UNCONFIRMED, afterInterrupt { UnlockOutcome.DELIVERY_UNCONFIRMED })
        assertEquals(UNCONFIRMED, afterInterrupt { throw CancellationException() })
        assertEquals(UNCONFIRMED, afterInterrupt { throw ClientException.ShutdownFailed("private") })
        assertEquals(UnlockOutcome.UNKNOWN.label, afterInterrupt { UnlockOutcome.UNKNOWN })
        assertEquals(UnlockOutcome.OBSERVED_UNLOCKED.label, afterInterrupt { UnlockOutcome.OBSERVED_UNLOCKED })
        assertEquals(UnlockOutcome.entries.size, UnlockOutcome.entries.map { it.label }.distinct().size)
    }

    @Test fun dismissedPromptAndRestoredAttemptCannotBeSubmitted() {
        val flow = UnlockFlow()
        val check = flow.begin(server)!!
        flow.checked(check, RequestStatus.Awaiting(ByteArray(16)))
        val prompt = flow.step as UnlockStep.Prompt
        flow.interrupt()
        assertNull(flow.take(prompt))
        val restored = UnlockFlow()
        assertNull(restored.take(prompt))
    }

    @Test fun persistedCodesRoundTripEveryNativeAndExceptionalOutcome() {
        for (native in UnlockOutcome.entries) {
            val result = UnlockResult.decode(UnlockResult.Reported(native).code)
            assertEquals(native, result.native)
            assertEquals(native.label, result.detail)
            assertEquals(native == UnlockOutcome.OBSERVED_UNLOCKED, result.label == "Successful")
        }
        assertSame(UnlockResult.Unconfirmed, UnlockResult.decode(UnlockResult.Unconfirmed.code))
        val rejected = UnlockResult.NotSubmitted("Client authorization failed")
        assertEquals(rejected.detail, UnlockResult.decode(rejected.code).detail)
    }

    @Test fun preSubmissionRejectionsAreDistinctFromUnconfirmedDelivery() = runBlocking {
        val check = UnlockStep.Checking(server)
        val sending = UnlockStep.Sending(UnlockStep.Prompt(check, ByteArray(16)))
        val failures = listOf(ClientException.InvalidPassphrase("private"), ClientException.InvalidResponse("private"),
            ClientException.UnexpectedAddress("private"), ClientException.IdentityVerification("private"),
            ClientException.Unauthorized("private"), ClientException.Unreachable("private"))
        val messages = failures.map { failure ->
            sending.deliver(fixture { _, _, _ -> throw failure }, byteArrayOf(1)).also {
                assertTrue(it is UnlockResult.NotSubmitted)
            }.detail
        }
        assertEquals(failures.size, messages.distinct().size)
        assertTrue(messages.all { "not submitted" in it && "private" !in it && it != UNCONFIRMED })
    }

    @Test fun onlyCheckingAndPromptOwnAnEntryWindow() {
        val flow = UnlockFlow()
        assertNull(flow.step.entryServer)
        val check = flow.begin(server)!!
        assertSame(server, check.entryServer)
        flow.checked(check, RequestStatus.Awaiting(ByteArray(16)))
        val prompt = flow.step as UnlockStep.Prompt
        assertSame(server, prompt.entryServer)
        val sending = flow.take(prompt)!!
        assertNull(sending.entryServer)
        flow.interrupt()
        assertSame(sending, flow.step)
        flow.finish(sending)
        assertNull(flow.step.entryServer)
    }

    @Test fun secretEncodingChecksBytesWithoutTruncation() {
        assertNull(encodePassphrase(""))
        assertNull(encodePassphrase("a".repeat(256)))
        assertNull(encodePassphrase("é".repeat(128)))
        assertNull(encodePassphrase("\uD800"))
        val text = "é".repeat(127) + " "
        assertArrayEquals(text.toByteArray(), encodePassphrase(text))
    }

    private fun fixture(send: suspend (Server, ByteArray, ByteArray) -> UnlockOutcome) =
        object : ClientSessionInterface {
            override suspend fun unlock(server: Server, requestId: ByteArray, passphrase: ByteArray) =
                send(server, requestId, passphrase)
            override suspend fun status(server: Server): RequestStatus = error("Unexpected Status")
            override suspend fun ping(server: Server) = error("Unexpected Ping")
            override fun cancelPending() = Unit
            override suspend fun shutdown() = Unit
        }
}
