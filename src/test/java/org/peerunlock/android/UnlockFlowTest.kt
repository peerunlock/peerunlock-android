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
        assertEquals(ServerStatus.StillLocked, sending.deliver(session, bytes).status)
        assertTrue(flow.finish(sending))
        assertFalse(flow.finish(sending))
        assertSame(UnlockStep.Idle, flow.step)
        assertNull(flow.take(prompt))
        assertEquals(1, calls)
    }

    @Test fun retiredPollAndExplicitRefreshCannotInterruptPendingSubmission() = runBlocking {
        val checks = StatusChecks(this)
        checks.start {}
        val late = CompletableDeferred<Unit>()
        val poll = checks.refresh(server.key, ::statusFailure, explicit = false) {
            withContext(NonCancellable) { late.await() }
            ServerStatus.NotAwaiting
        }!!
        yield()
        val flow = UnlockFlow()
        val fresh = flow.begin(server)!!
        checks.stop()
        checks.record(server.key, ServerStatus.Awaiting)
        flow.checked(fresh, RequestStatus.Awaiting(ByteArray(16)))
        val prompt = flow.step as UnlockStep.Prompt
        val sending = flow.take(prompt)!!
        val reply = CompletableDeferred<UnlockOutcome>()
        var sends = 0
        val transaction = async(start = CoroutineStart.UNDISPATCHED) {
            sending.deliver(fixture { _, _, _ -> sends++; reply.await() }, byteArrayOf(1))
        }
        checks.refreshAll(listOf(server), true, ::statusFailure) { error("Poll during unlock") }
        assertNull(checks.refresh(server.key, ::statusFailure) { error("Poll during unlock") })
        late.complete(Unit)
        poll.join()
        assertSame(ServerStatus.Awaiting, checks[server.key])
        assertTrue(transaction.isActive)
        assertNull(flow.take(prompt))
        reply.complete(UnlockOutcome.OBSERVED_UNLOCKED)
        assertSame(ServerStatus.Unlocked, transaction.await().status)
        assertTrue(flow.finish(sending))
        assertEquals(1, sends)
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
        runBlocking {
            val checks = StatusChecks(this)
            val marker = listOf(server.key, server.pin)
            checks.restoreInterruptedSubmission(listOf(server.copy(pin = "ab".repeat(32))), marker)
            assertNull(checks.outcome(server.key))
            checks.restoreInterruptedSubmission(listOf(server), marker)
            assertEquals(UNCONFIRMED, checks.outcome(server.key)?.detail)
        }
    }

    @Test fun preSubmissionRejectionsAreDistinctFromUnconfirmedDelivery() = runBlocking {
        val check = UnlockStep.Checking(server)
        val sending = UnlockStep.Sending(UnlockStep.Prompt(check, ByteArray(16)))
        val failures = listOf(ClientException.InvalidPassphrase("private"), ClientException.InvalidResponse("private"),
            ClientException.UnexpectedAddress("private"), ClientException.IdentityVerification("private"),
            ClientException.Unauthorized("private"), ClientException.Unreachable("private"))
        val messages = failures.map { failure ->
            sending.deliver(fixture { _, _, _ -> throw failure }, byteArrayOf(1)).also {
                assertEquals(ServerStatus.NotSubmitted, it.status)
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
