package org.peerunlock.android

import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.openSession

internal data class NetworkConfig(val network: Network, val links: LinkProperties) {
    // The native resolver accepts IP literals without Android's interface scope suffix.
    val dns = links.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
}

// Process-wide limits include opening and draining handles. Allow a fresh pool while
// its predecessor closes, even across ViewModels. Delivery never queues behind polling.
private val ordinaryEndpoints = Semaphore(4)
private val transactionEndpoints = Semaphore(2)

// Main-thread confined. One owner per preset, from permit acquisition through close.
// Cancelling a reader only drops its await. Retiring the pool cancels the owners.
internal class NetworkSessions(
    private val slots: Semaphore,
    dispatcher: CoroutineDispatcher,
    private val open: suspend Job.(Boolean) -> ClientSession,
) {
    constructor(identity: IdentityStore, config: NetworkConfig, transaction: Boolean = false) : this(
        if (transaction) transactionEndpoints else ordinaryEndpoints, Dispatchers.Main.immediate, { direct ->
            val seed = withContext(Dispatchers.IO) {
                try {
                    identity.readSeed()
                } catch (_: Exception) {
                    throw InaccessibleSeed()
                }
            }
            try {
                ensureActive()
                openSession(seed, direct, config.dns)
            } finally {
                seed.fill(0)
            }
        })

    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(lifetime + dispatcher)
    private val endpoints = mutableMapOf<Boolean, CompletableDeferred<ClientSession>>()

    suspend fun session(direct: Boolean): ClientSession {
        lifetime.ensureActive()
        val opening = endpoints[direct] ?: CompletableDeferred<ClientSession>(lifetime).also { result ->
            endpoints[direct] = result
            scope.launch { slots.withPermit { ownEndpoint(direct, result) } }
        }
        return opening.await().also { lifetime.ensureActive() }
    }

    private suspend fun ownEndpoint(direct: Boolean, result: CompletableDeferred<ClientSession>) {
        // Keep ownership of the seed and any handle returned by an in-flight bind.
        val endpoint = try {
            withContext(NonCancellable) { lifetime.open(direct) }
        } catch (e: Exception) {
            endpoints.remove(direct, result)
            result.completeExceptionally(e)
            return
        }
        endpoint.use {
            try {
                result.complete(it)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    it.cancelPending()
                    it.shutdown()
                }
            }
        }
    }

    fun retire() {
        lifetime.cancel()
        endpoints.clear()
    }
}
