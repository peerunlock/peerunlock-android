package org.peerunlock.android

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.Server
import uniffi.peerunlock_mobile.generatePrivateKey
import uniffi.peerunlock_mobile.publicId

@RunWith(AndroidJUnit4::class)
class StatusCancellationTest {
    private fun target(socket: DatagramSocket): Server {
        val seed = ByteBuffer.allocateDirect(32)
        try {
            generatePrivateKey(seed)
            return Server(publicId(seed), "127.0.0.1:${socket.localPort}")
        } finally {
            seed.clear()
            while (seed.hasRemaining()) seed.put(0)
        }
    }

    private suspend fun awaitDial(socket: DatagramSocket) = withContext(Dispatchers.IO) {
        socket.soTimeout = 5_000
        socket.receive(DatagramPacket(ByteArray(2048), 2048))
    }

    @Test fun cancellingOneWaiterAndOneNativeDialPreservesTheSharedSession() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(connectivity.activeNetwork)
        val config = NetworkConfig(network, requireNotNull(connectivity.getLinkProperties(network)))
        val alias = "status-test-" + UUID.randomUUID()
        val identity = IdentityStore(context, alias)
        try {
            identity.create()
            withContext(Dispatchers.Main.immediate) {
                val pool = NetworkSessions(identity, config)
                try {
                    // Both waiters suspend on the same opening before Main resumes it.
                    val first = async(start = CoroutineStart.UNDISPATCHED) { pool.session(true) }
                    val second = async(start = CoroutineStart.UNDISPATCHED) { pool.session(true) }
                    first.cancelAndJoin()
                    val session = second.await()
                    val loopback = InetAddress.getByName("127.0.0.1")
                    DatagramSocket(0, loopback).use { silent ->
                        DatagramSocket(0, loopback).use { sibling ->
                            val cancelled = async { pool.status(session, target(silent)) }
                            val other = async {
                                try {
                                    pool.status(session, target(sibling))
                                    error("Silent peer returned a status")
                                } catch (e: ClientException) {
                                    e
                                }
                            }
                            awaitDial(silent)
                            awaitDial(sibling)
                            withTimeout(2_000) { cancelled.cancelAndJoin() }
                            assertTrue(other.isActive)
                            val failure = withTimeout(30_000) { other.await() }
                            assertTrue(failure is ClientException.TimedOut || failure is ClientException.Unreachable)
                        }
                    }
                    assertSame(session, pool.session(true))
                    DatagramSocket(0, loopback).use { next ->
                        val addr = target(next)
                        val server = SavedServer("silent", "Silent peer", addr.serverId, addr.directAddress)
                        var reads = 0
                        val replacement = CompletableDeferred<Unit>()
                        val checks = StatusChecks(this, read = {
                            if (++reads == 2) replacement.complete(Unit)
                            val endpoint = pool.session(true)
                            beginStatus()
                            pool.status(endpoint, it.target()).rowStatus
                        }, failure = ::statusFailure, elapsed = SystemClock::elapsedRealtime)
                        try {
                            checks.reconcile(listOf(server), true, null)
                            awaitDial(next)
                            checks.refresh(server.key)
                            withTimeout(2_000) { replacement.await() }
                            val row = checkNotNull(checks[server.key])
                            withTimeout(30_000) { while (row.latest == null) delay(25) }
                            assertTrue(row.latest?.status is ServerStatus.UnreachableRow)
                            assertNull(row.progress)
                        } finally {
                            checks.stop()
                        }
                    }
                    // Retire during a real dial. A fresh pool can open while the first drains.
                    DatagramSocket(0, loopback).use { retiring ->
                        val dial = async {
                            try {
                                pool.status(session, target(retiring))
                                error("Silent peer returned a status")
                            } catch (failure: ClientException) {
                                failure
                            }
                        }
                        awaitDial(retiring)
                        pool.retire()
                        val fresh = NetworkSessions(identity, config)
                        try {
                            withTimeout(30_000) {
                                val replacement = fresh.session(true)
                                assertNotSame(session, replacement)
                                assertTrue(dial.await() is ClientException.Cancelled)
                                while (!session.uniffiIsDestroyed) delay(25)
                                DatagramSocket(0, loopback).use { peer ->
                                    val next = async { fresh.status(replacement, target(peer)) }
                                    awaitDial(peer)
                                    next.cancelAndJoin()
                                }
                            }
                        } finally {
                            fresh.retire()
                        }
                    }
                } finally {
                    pool.retire()
                }
            }
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            File(context.noBackupFilesDir, alias).delete()
        }
        Unit
    }
}
