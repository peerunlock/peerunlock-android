package org.peerunlock.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.NoHandle

class NetworkSessionsTest {
    private class Endpoint : ClientSession(NoHandle) {
        var cancellations = 0
        val drain = CompletableDeferred<Unit>()
        override fun cancelPending() { cancellations++ }
        override suspend fun shutdown() { drain.await() }
    }

    @Test fun retirementDuringBindDisposesLateHandleWithoutBlockingTheFirstReplacement() = runBlocking {
        val slots = Semaphore(2)
        val opened = CompletableDeferred<Endpoint>()
        val late = Endpoint()
        val fresh = Endpoint()
        val first = NetworkSessions(slots, Dispatchers.Unconfined) { opened.await() }
        val waiter = async(Dispatchers.Unconfined) { first.session(true) }
        first.retire()
        assertTrue(waiter.isCancelled)
        val next = NetworkSessions(slots, Dispatchers.Unconfined) { fresh }
        assertSame(fresh, next.session(true))
        opened.complete(late)
        assertEquals(1, late.cancellations)
        assertFalse(late.uniffiIsDestroyed)
        late.drain.complete(Unit)
        assertTrue(late.uniffiIsDestroyed)
        assertSame(fresh, next.session(true))
        assertEquals(0, fresh.cancellations)
        next.retire()
        fresh.drain.complete(Unit)
        assertEquals(2, slots.availablePermits)
    }

    @Test fun repeatedRetirementWhileShutdownIsHeldBoundsHandlesAndDropsQueuedOpens() = runBlocking {
        val slots = Semaphore(4)
        val endpoints = mutableListOf<Endpoint>()
        fun pool() = NetworkSessions(slots, Dispatchers.Unconfined) { Endpoint().also { endpoints.add(it) } }
        repeat(100) {
            val current = pool()
            val waiter = async(Dispatchers.Unconfined) { current.session(true) }
            current.retire()
            current.retire()
            assertTrue(waiter.isCompleted)
        }
        assertEquals(4, endpoints.size)
        assertTrue(endpoints.all { it.cancellations == 1 && !it.uniffiIsDestroyed })
        val current = pool()
        val next = async(Dispatchers.Unconfined) { current.session(true) }
        assertTrue(next.isActive)
        endpoints.first().drain.complete(Unit)
        assertEquals(5, endpoints.size)
        assertSame(endpoints.last(), next.await())
        current.retire()
        endpoints.forEach { it.drain.complete(Unit) }
        assertTrue(endpoints.all { it.cancellations == 1 && it.uniffiIsDestroyed })
        assertEquals(4, slots.availablePermits)
    }

    @Test fun cancellingAWaiterKeepsTheSharedOpeningAndFailedOpensCanRetry() = runBlocking {
        val slots = Semaphore(1)
        val gate = CompletableDeferred<Unit>()
        val endpoint = Endpoint()
        var attempts = 0
        val pool = NetworkSessions(slots, Dispatchers.Unconfined) {
            if (++attempts == 1) throw InaccessibleSeed()
            gate.await()
            endpoint
        }
        try {
            pool.session(false)
            fail("Expected open failure")
        } catch (_: InaccessibleSeed) {
            assertEquals(1, slots.availablePermits)
        }
        val first = async(Dispatchers.Unconfined) { pool.session(false) }
        val second = async(Dispatchers.Unconfined) { pool.session(false) }
        first.cancel()
        gate.complete(Unit)
        assertSame(endpoint, second.await())
        assertEquals(2, attempts)
        pool.retire()
        endpoint.drain.complete(Unit)
        assertEquals(1, slots.availablePermits)
    }
}
