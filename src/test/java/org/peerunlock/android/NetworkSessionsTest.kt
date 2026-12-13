package org.peerunlock.android

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.NoHandle
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.Server

class NetworkSessionsTest {
    private class Endpoint : ClientSession(NoHandle) {
        var shutdowns = 0
        val drain = CompletableDeferred<Unit>()
        override suspend fun shutdown() { shutdowns++; drain.await() }
    }

    @Test fun retirementDuringBindDisposesLateHandleWithoutBlockingTheFirstReplacement() = runBlocking {
        val slots = EndpointSlots(2)
        val opened = CompletableDeferred<Endpoint>()
        val late = Endpoint()
        val fresh = Endpoint()
        val first = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) { opened.await() }
        val waiter = async(Dispatchers.Unconfined) { first.session(true) }
        first.retire()
        assertTrue(waiter.isCancelled)
        val next = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) { fresh }
        assertSame(fresh, next.session(true))
        opened.complete(late)
        assertEquals(1, late.shutdowns)
        assertFalse(late.uniffiIsDestroyed)
        late.drain.complete(Unit)
        assertTrue(late.uniffiIsDestroyed)
        assertSame(fresh, next.session(true))
        assertEquals(0, fresh.shutdowns)
        next.retire()
        fresh.drain.complete(Unit)
        assertEquals(2, slots.permits.availablePermits)
    }

    @Test fun repeatedRetirementWhileShutdownIsHeldBoundsHandlesAndDropsQueuedOpens() = runBlocking {
        val slots = EndpointSlots(4)
        val endpoints = mutableListOf<Endpoint>()
        fun pool() = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) { Endpoint().also { endpoints.add(it) } }
        repeat(100) {
            val current = pool()
            val waiter = async(Dispatchers.Unconfined) { current.session(true) }
            current.retire()
            current.retire()
            assertTrue(waiter.isCompleted)
        }
        assertEquals(4, endpoints.size)
        assertTrue(endpoints.all { it.shutdowns == 1 && !it.uniffiIsDestroyed })
        val current = pool()
        val next = async(Dispatchers.Unconfined) { current.session(true) }
        assertTrue(next.isActive)
        endpoints.first().drain.complete(Unit)
        assertEquals(5, endpoints.size)
        assertSame(endpoints.last(), next.await())
        current.retire()
        endpoints.forEach { it.drain.complete(Unit) }
        assertTrue(endpoints.all { it.shutdowns == 1 && it.uniffiIsDestroyed })
        assertEquals(4, slots.permits.availablePermits)
    }

    @Test fun cancellingAWaiterKeepsTheSharedOpeningAndFailedOpensCanRetry() = runBlocking {
        val slots = EndpointSlots(1)
        val gate = CompletableDeferred<Unit>()
        val endpoint = Endpoint()
        var attempts = 0
        val pool = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) {
            if (++attempts == 1) throw InaccessibleSeed()
            gate.await()
            endpoint
        }
        try {
            pool.session(false)
            fail("Expected open failure")
        } catch (_: InaccessibleSeed) {
            assertEquals(1, slots.permits.availablePermits)
        }
        val first = async(Dispatchers.Unconfined) { pool.session(false) }
        val second = async(Dispatchers.Unconfined) { pool.session(false) }
        first.cancel()
        gate.complete(Unit)
        assertSame(endpoint, second.await())
        assertEquals(2, attempts)
        pool.retire()
        endpoint.drain.complete(Unit)
        assertEquals(1, slots.permits.availablePermits)
    }

    private class Queue : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }
    }

    @Test fun retirementAfterReadyStillCollectsAndDisposesTheOpening() = runBlocking {
        val main = Queue()
        val io = Queue()
        val slots = EndpointSlots(1)
        val ready = CompletableDeferred<Unit>()
        val endpoint = Endpoint()
        var collected = false
        val pool = NetworkSessions(slots, main, io) {
            ready.await()
            collected = true
            endpoint
        }
        val waiter = async(main) { pool.session(true) }
        main.drain()
        io.drain()
        ready.complete(Unit) // Model the Ready callback with collection still queued.
        pool.retire()
        main.drain()
        assertFalse(collected)
        assertTrue(waiter.isCancelled)
        io.drain()
        assertTrue(collected)
        endpoint.drain.complete(Unit)
        repeat(3) { main.drain(); io.drain() }
        assertEquals(1, endpoint.shutdowns)
        assertTrue(endpoint.uniffiIsDestroyed)
        assertEquals(1, slots.permits.availablePermits)
    }

    @Test fun immediateReadyHandleSurvivesCancellationOnReturnToMain() = runBlocking {
        val main = Queue()
        val io = Queue()
        val slots = EndpointSlots(1)
        val endpoint = Endpoint()
        var opens = 0
        val pool = NetworkSessions(slots, main, io) { opens++; endpoint }
        val waiter = async(main) { pool.session(true) }
        main.drain()
        assertEquals(0, opens)
        io.drain() // Open returned synchronously. Its result is queued for the owner.
        assertEquals(1, opens)
        waiter.cancel()
        pool.retire()
        main.drain()
        assertTrue(waiter.isCancelled)
        assertEquals(0, endpoint.shutdowns)
        io.drain()
        assertEquals(1, endpoint.shutdowns)
        endpoint.drain.complete(Unit)
        io.drain()
        main.drain()
        assertFalse(endpoint.uniffiIsDestroyed)
        assertEquals(0, slots.permits.availablePermits)
        io.drain()
        main.drain()
        assertTrue(endpoint.uniffiIsDestroyed)
        assertEquals(1, slots.permits.availablePermits)
    }

    @Test fun retirementBeforeWorkerAdmissionSkipsOpen() = runBlocking {
        val io = Queue()
        val slots = EndpointSlots(1)
        val pool = NetworkSessions(slots, Dispatchers.Unconfined, io) { throw AssertionError("Retired open") }
        val waiter = async(Dispatchers.Unconfined) { pool.session(false) }
        pool.retire()
        io.drain()
        assertTrue(waiter.isCancelled)
        assertEquals(1, slots.permits.availablePermits)
    }

    @Test fun terminalFailureQuarantinesOnlyItsSlotAcrossPools() = runBlocking {
        val slots = EndpointSlots(2)
        fun pool(endpoint: Endpoint) = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) { endpoint }
        val failed = Endpoint()
        val old = pool(failed)
        old.session(true)
        old.retire()
        failed.drain.completeExceptionally(ClientException.ShutdownFailed("private"))
        old.retire()
        assertTrue(slots.impaired)
        assertEquals(1, slots.permits.availablePermits)
        assertFalse(failed.uniffiIsDestroyed)
        assertEquals(1, failed.shutdowns)
        assertTrue(runCatching { old.session(true) }.exceptionOrNull() is CancellationException)
        val healthy = Endpoint()
        val fresh = pool(healthy)
        assertSame(healthy, fresh.session(true))
        val queued = async(Dispatchers.Unconfined) { fresh.session(false) }
        assertTrue(queued.isActive)
        fresh.retire()
        healthy.drain.complete(Unit)
        assertTrue(queued.isCancelled)
        assertTrue(healthy.uniffiIsDestroyed)
        assertEquals(1, slots.permits.availablePermits)
        assertEquals(1, failed.shutdowns)
    }

    @Test fun cancelledShutdownWaiterRejoinsWithoutReturningCapacity() = runBlocking {
        val slots = EndpointSlots(1)
        val receipt = CompletableDeferred<Unit>()
        var joins = 0
        val endpoint = object : ClientSession(NoHandle) {
            override suspend fun shutdown() {
                if (++joins == 1) {
                    currentCoroutineContext().cancel()
                    awaitCancellation()
                }
                receipt.await()
            }
        }
        val pool = NetworkSessions(slots, Dispatchers.Unconfined, Dispatchers.Unconfined) { endpoint }
        pool.session(false)
        pool.retire()
        assertEquals(2, joins)
        assertFalse(slots.impaired)
        assertFalse(endpoint.uniffiIsDestroyed)
        assertEquals(0, slots.permits.availablePermits)
        receipt.complete(Unit)
        assertTrue(endpoint.uniffiIsDestroyed)
        assertEquals(1, slots.permits.availablePermits)
    }

    @Test fun replacementBackgroundAndNetworkRetirementRejectQueuedResults() {
        val main = Queue()
        val io = Queue()
        val slots = EndpointSlots(2)
        val server = SavedServer("row", "Lab", "01".repeat(32), null)
        var calls = 0
        fun pool() = NetworkSessions(slots, main, io) {
            object : ClientSession(NoHandle) {
                override suspend fun status(server: Server): RequestStatus {
                    calls++
                    return if (calls == 4) RequestStatus.NotAwaiting else RequestStatus.Awaiting(ByteArray(16))
                }
                override suspend fun shutdown() = Unit
            }
        }
        var current = pool()
        val scope = CoroutineScope(main)
        val checks = StatusChecks(scope, read = {
            val owner = current
            val endpoint = owner.session(false)
            beginStatus()
            owner.status(endpoint, it.target()).rowStatus
        }, failure = ::statusFailure, elapsed = { 0L }, sleep = { awaitCancellation() })
        fun resume() = checks.reconcile(listOf(server), true, null)
        fun open() { main.drain(); io.drain(); main.drain() }
        resume()
        open()
        val row = checks[server.key]!!
        io.drain()
        assertEquals(1, calls)
        checks.refresh(server.key)
        main.drain()
        assertNull(row.latest)
        io.drain()
        assertEquals(2, calls)
        checks.stop() // Background inside grace, then return with the same pool.
        resume()
        main.drain()
        assertNull(row.latest)
        io.drain()
        assertEquals(3, calls)
        checks.stop()
        current.retire() // Network generation changed before the third result reached Main.
        current = pool()
        resume()
        open()
        assertNull(row.latest)
        assertNull(row.awaitingPeriod)
        io.drain()
        main.drain()
        assertEquals(4, calls)
        assertSame(ServerStatus.NotAwaiting, row.latest?.status)
        checks.stop()
        current.retire()
        repeat(3) { main.drain(); io.drain() }
        scope.cancel()
        assertEquals(2, slots.permits.availablePermits)
    }

    @Test fun ioOwnsNativeCallsWhileMainPublishesAndSiblingsRemainIndependent() = runBlocking {
        val mainThread = Thread.currentThread()
        val main = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val slots = EndpointSlots(1)
        val started = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val published = CompletableDeferred<Unit>()
        val endpoint = object : ClientSession(NoHandle) {
            override suspend fun status(server: Server): RequestStatus {
                assertNotSame(mainThread, Thread.currentThread())
                if (server.serverId.startsWith("02")) return RequestStatus.NotAwaiting
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    assertNotSame(mainThread, Thread.currentThread())
                    disposed.complete(Unit)
                }
            }
            override suspend fun shutdown() {
                assertNotSame(mainThread, Thread.currentThread())
                closing.complete(Unit)
                disposed.await()
            }
            override fun close() {
                assertNotSame(mainThread, Thread.currentThread())
                super.close()
            }
        }
        val pool = NetworkSessions(slots, main, Dispatchers.IO) {
            assertNotSame(mainThread, Thread.currentThread())
            endpoint
        }
        val checks = StatusChecks(this, read = {
            val handle = pool.session(false)
            assertSame(mainThread, Thread.currentThread())
            beginStatus()
            pool.status(handle, it.target()).rowStatus
        }, failure = ::statusFailure, elapsed = { 0L }, trace = { _, stage ->
            assertSame(mainThread, Thread.currentThread())
            if (stage == "published") published.complete(Unit)
        })
        val slow = SavedServer("a", "A", "01".repeat(32), null)
        val fast = SavedServer("b", "B", "02".repeat(32), null)
        withTimeout(5_000) {
            checks.reconcile(listOf(slow), true, null)
            started.await()
            checks.reconcile(listOf(slow, fast), true, null)
            published.await()
            assertSame(ServerStatus.NotAwaiting, checks[fast.key]?.latest?.status)
            assertFalse(disposed.isCompleted)
            pool.retire()
            closing.await()
            assertFalse(endpoint.uniffiIsDestroyed)
            assertEquals(0, slots.permits.availablePermits)
            checks.stop()
            disposed.await()
            while (slots.permits.availablePermits == 0) yield()
            assertTrue(endpoint.uniffiIsDestroyed)
            assertFalse(slots.impaired)
        }
    }
}
