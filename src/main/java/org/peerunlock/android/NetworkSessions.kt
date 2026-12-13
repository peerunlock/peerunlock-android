package org.peerunlock.android

import android.net.LinkProperties
import android.net.Network
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.Server
import uniffi.peerunlock_mobile.openSession

internal data class NetworkConfig(val network: Network, val links: LinkProperties) {
    // The native resolver accepts IP literals without Android's interface scope suffix.
    val dns = links.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
}

// Main owns the process-wide budgets, including opening, draining and failed handles.
// A terminal failure keeps both the wrapper and its permit until process exit.
internal class EndpointSlots(limit: Int) {
    val permits = Semaphore(limit)
    private val failed = mutableStateListOf<ClientSession>()
    val impaired get() = failed.isNotEmpty()
    fun quarantine(endpoint: ClientSession) { failed.add(endpoint) }
}

private val ordinaryEndpoints = EndpointSlots(4)
private val transactionEndpoints = EndpointSlots(2)
internal val endpointCleanupFailed get() = ordinaryEndpoints.impaired || transactionEndpoints.impaired

// Main-thread confined. One owner per preset, from permit acquisition through close.
// Cancelling a reader only drops its await. Retiring the pool cancels the owners.
internal class NetworkSessions(
    private val slots: EndpointSlots,
    dispatcher: CoroutineDispatcher,
    private val native: CoroutineDispatcher,
    private val open: suspend Job.(Boolean) -> ClientSession,
) {
    constructor(identity: IdentityStore, config: NetworkConfig, transaction: Boolean = false) : this(
        if (transaction) transactionEndpoints else ordinaryEndpoints, Dispatchers.Main.immediate, Dispatchers.IO, { direct ->
            val seed = try {
                identity.readSeed()
            } catch (_: Exception) {
                throw InaccessibleSeed()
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
            scope.launch { ownEndpoint(direct, result) }
        }
        return opening.await().also { lifetime.ensureActive() }
    }

    // A reader owns its cancellable UniFFI future, including disposal on the worker.
    suspend fun status(endpoint: ClientSession, target: Server) = withContext(native) {
        lifetime.ensureActive()
        endpoint.status(target)
    }

    private suspend fun ownEndpoint(direct: Boolean, result: CompletableDeferred<ClientSession>) {
        slots.permits.acquire()
        val endpoint = try {
            // Protect both Ready collection and dispatch back to Main. Combining the
            // dispatcher and NonCancellable would allow cancellation on that return.
            withContext(NonCancellable) {
                withContext(native) {
                    lifetime.ensureActive()
                    lifetime.open(direct)
                }
            }
        } catch (e: Exception) {
            endpoints.remove(direct, result)
            slots.permits.release()
            result.completeExceptionally(e)
            return
        }
        try {
            result.complete(endpoint)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { settle(endpoint) }
        }
    }

    private suspend fun settle(endpoint: ClientSession) {
        try {
            // The first poll closes admission and signals all subscribers. A cancelled
            // waiter can rejoin the same cleanup, even if its entire job was cancelled.
            while (true) {
                try {
                    withContext(native) { endpoint.shutdown() }
                    break
                } catch (_: CancellationException) {
                    yield()
                }
            }
            withContext(native) { endpoint.close() }
        } catch (_: Exception) {
            // ShutdownFailed is terminal. Other teardown errors also lack a receipt.
            slots.quarantine(endpoint)
            return
        }
        slots.permits.release()
    }

    fun retire() {
        lifetime.cancel()
        endpoints.clear()
    }
}
