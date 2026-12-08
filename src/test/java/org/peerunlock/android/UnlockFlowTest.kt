package org.peerunlock.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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
            assertEquals(status.label, (flow.step as UnlockStep.Result).message)
        }
        val flow = UnlockFlow()
        val first = flow.begin(server)!!
        flow.interrupt()
        flow.dismiss()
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
        flow.finish(sending, sending.deliver(session, bytes))
        assertEquals(UnlockOutcome.NEW_REQUEST.label, (flow.step as UnlockStep.Result).message)
        assertNull(flow.take(prompt))
        assertEquals(1, calls)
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
            flow.dismiss()
            assertSame(sending, flow.step)
            assertNull(flow.begin(server))
            releaseReply.complete(Unit)
            flow.finish(sending, transaction.await())
            return (flow.step as UnlockStep.Result).message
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
        val restored = UnlockFlow(listOf(server.name))
        assertEquals(UNCONFIRMED, (restored.step as UnlockStep.Result).message)
        assertNull(restored.take(prompt))
        assertEquals(UnlockOutcome.STALE.label,
            (UnlockFlow(listOf(server.name, UnlockOutcome.STALE.label)).step as UnlockStep.Result).message)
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
