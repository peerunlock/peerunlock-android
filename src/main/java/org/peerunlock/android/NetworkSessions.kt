package org.peerunlock.android

import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.openSession

internal data class NetworkConfig(val network: Network, val links: LinkProperties) {
    // The native resolver accepts IP literals without Android's interface scope suffix.
    val dns = links.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
}

// Main-thread confined. Opening and closing have their own lifetime so an Activity stop
// during bind still disposes the returned handle. One endpoint per transport preset.
internal class NetworkSessions(private val identity: IdentityStore, private val config: NetworkConfig) {
    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(lifetime + Dispatchers.Main.immediate)
    private val endpoints = mutableMapOf<Boolean, Deferred<ClientSession>>()
    private var retired = false

    suspend fun session(direct: Boolean): ClientSession {
        check(!retired)
        val opening = endpoints.getOrPut(direct) {
            scope.async {
                val seed = withContext(Dispatchers.IO) {
                    try {
                        identity.readSeed()
                    } catch (_: Exception) {
                        throw InaccessibleSeed()
                    }
                }
                try {
                    check(!retired)
                    openSession(seed, direct, config.dns)
                } finally {
                    seed.fill(0)
                }
            }
        }
        try {
            val endpoint = opening.await()
            check(!retired)
            return endpoint
        } catch (e: Exception) {
            if (opening.isCancelled) endpoints.remove(direct, opening)
            throw e
        }
    }

    fun retire() {
        if (retired) return
        retired = true
        for (opening in endpoints.values) {
            scope.launch {
                val endpoint = try { opening.await() } catch (_: Exception) { return@launch }
                try {
                    endpoint.cancelPending()
                    endpoint.shutdown()
                } finally {
                    endpoint.close()
                }
            }
        }
        endpoints.clear()
        lifetime.complete()
    }
}
