package org.peerunlock.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.UnlockOutcome
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class CredentialsTest {
    private val server = SavedServer("first", "Lab", "01".repeat(32), null)
    private val envelope = Envelope(ByteArray(12), ByteArray(17))

    private inner class Fixture : CredentialRecords, CredentialKeys {
        val credentials = Credentials(this, this)
        var key = false
        var verified: Boolean? = null
        val events = mutableListOf<String>()
        val failures = mutableSetOf<String>()

        private fun event(name: String) {
            events.add(name)
            check(name !in failures)
        }
        override fun credentialStates(): Map<String, Boolean> {
            event("snapshot")
            return verified?.let { mapOf(server.key to it) }.orEmpty()
        }
        override fun verification(id: String): Boolean? {
            event("read")
            return verified
        }
        override fun insertCredential(server: SavedServer, envelope: Envelope) {
            event("insert")
            check(verified == null && key)
            verified = false
            event("acknowledge")
        }
        override fun verifyCredential(id: String) {
            event("verify")
            check(verified != null)
            verified = true
        }
        override fun deleteCredential(id: String) {
            event("forget")
            verified = null
        }
        override fun remove(id: String) {
            event("delete key")
            check(verified == null)
            key = false
        }
        override fun sweep(live: Set<String>) {
            event("sweep")
            if (server.key !in live) key = false
        }
        override fun generate(id: String): Cipher {
            event("generate")
            check(!key)
            key = true
            return Cipher.getInstance("AES/GCM/NoPadding")
        }
        suspend fun save(replace: Boolean = false) = credentials.save(server, replace) {
            event("authorize")
            envelope
        }
    }

    @Test fun orphanIsRetiredBeforeSaveAndEnrolledKeyIsNeverReused() = runBlocking {
        val f = Fixture()
        f.key = true
        f.save()
        assertEquals(listOf("read", "delete key", "generate", "authorize", "insert", "acknowledge"), f.events)
        assertEquals(false, f.verified)
        assertTrue(runCatching { f.save() }.isFailure)
        assertEquals(1, f.events.count { it == "generate" })
    }

    @Test fun destructiveReplacementStopsAtEachFailure() = runBlocking {
        for (failure in listOf("forget", "delete key", "generate", "authorize", "insert", "acknowledge")) {
            val f = Fixture()
            f.verified = true
            f.key = true
            f.failures.add(failure)
            assertTrue(runCatching { f.save(replace = true) }.isFailure)
            when (failure) {
                "forget" -> {
                    assertEquals(listOf("forget"), f.events)
                    assertEquals(true, f.verified)
                    assertTrue(f.key)
                }
                "delete key" -> {
                    assertNull(f.verified)
                    assertTrue(f.key)
                    assertFalse("generate" in f.events)
                }
                "acknowledge" -> {
                    assertEquals(false, f.verified)
                    assertTrue(f.key)
                }
                else -> {
                    assertNull(f.verified)
                    assertFalse(f.key)
                }
            }
        }
    }

    @Test fun failedReadAfterCommitPreventsKeyDestruction() = runBlocking {
        val f = Fixture()
        val result = runCatching {
            f.credentials.save(server, false) {
                f.failures.addAll(listOf("acknowledge", "read"))
                envelope
            }
        }
        assertTrue(result.isFailure)
        assertTrue(f.key)
        assertEquals(false, f.verified)
        assertEquals("read", f.events.last())
    }

    @Test fun cancelledReplacementDoesNotRestoreOldCredential() = runBlocking {
        val f = Fixture()
        f.verified = true
        f.key = true
        val result = runCatching {
            f.credentials.save(server, true) { throw CancellationException() }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNull(f.verified)
        assertFalse(f.key)
    }

    @Test fun forgetIsRepeatableAndSweepRequiresDatabaseSnapshot() {
        for (key in listOf(false, true)) for (record in listOf(null, false, true)) {
            val f = Fixture()
            f.key = key
            f.verified = record
            repeat(2) { f.credentials.forget(server.key) }
            assertNull(f.verified)
            assertFalse(f.key)
        }
        val f = Fixture()
        f.key = true
        f.failures.add("snapshot")
        assertTrue(runCatching { f.credentials.cleanup() }.isFailure)
        assertTrue(f.key)
        f.failures.clear()
        f.credentials.cleanup()
        assertFalse(f.key)
    }

    @Test fun bothVerificationStatesFollowOnlyTheNativeOutcome() {
        for (initial in listOf(true, false)) for (outcome in UnlockOutcome.entries + listOf(null)) {
            val f = Fixture()
            f.key = true
            f.verified = initial
            f.credentials.applyOutcome(server, outcome)
            assertEquals(when (outcome) {
                UnlockOutcome.NEW_REQUEST -> null
                UnlockOutcome.OBSERVED_UNLOCKED -> true
                else -> initial
            }, f.verified)
            assertEquals(outcome != UnlockOutcome.NEW_REQUEST, f.key)
        }
    }

    @Test fun authenticatedDataBindsRowAndPinAndRejectsTagDamage() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(credentialAad(server))
        }
        val original = byteArrayOf(42)
        val sealed = encrypt.doFinal(original)
        fun open(row: SavedServer) = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypt.iv))
            updateAAD(credentialAad(row))
            doFinal(sealed)
        }
        assertArrayEquals(original, open(server.copy(name = "Changed", direct = "[::1]:1234")))
        for (other in listOf(server.copy(key = "second"), server.copy(pin = "02".repeat(32)))) {
            assertThrows(AEADBadTagException::class.java) { open(other) }
        }
        sealed[0] = sealed[0].inc()
        assertThrows(AEADBadTagException::class.java) { open(server) }
    }

    @Test fun successRequiresLivePromptAndItsExactCipher() {
        val old = CompletableDeferred<Boolean>()
        val live = CompletableDeferred<Boolean>()
        val expected = Cipher.getInstance("AES/GCM/NoPadding")
        val stale = Cipher.getInstance("AES/GCM/NoPadding")
        assertFalse(matchesBiometricAuthorization(null, old, expected, expected, true))
        assertFalse(matchesBiometricAuthorization(live, old, expected, expected, true))
        assertFalse(matchesBiometricAuthorization(live, live, expected, stale, true))
        assertFalse(matchesBiometricAuthorization(live, live, expected, null, true))
        assertFalse(matchesBiometricAuthorization(live, live, expected, expected, false))
        assertTrue(matchesBiometricAuthorization(live, live, expected, expected, true))
    }

    @Test fun promptSuccessWaitsForForegroundAndCannotOutliveCancellation() = runBlocking {
        val foreground = MutableStateFlow(false)
        val result = CompletableDeferred(PromptDecision.Authorized)
        var consumed = 0
        fun waitForHost() = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitBiometricResult(result, foreground) { true }
            consumed++
        }
        val cancelled = waitForHost()
        assertEquals(0, consumed)
        cancelled.cancelAndJoin()
        foreground.value = true
        yield()
        assertEquals(0, consumed)
        foreground.value = false
        val live = waitForHost()
        foreground.value = true
        live.join()
        assertEquals(1, consumed)
        assertTrue(runCatching { awaitBiometricResult(result, foreground) { false } }.isFailure)
    }

    @Test fun promptDistinguishesManualChoiceFromAuthenticationFailureAndCancellation() = runBlocking {
        val foreground = MutableStateFlow(true)
        suspend fun failure(decision: PromptDecision) = runCatching {
            awaitBiometricResult(CompletableDeferred(decision), foreground) { true }
        }.exceptionOrNull()
        assertTrue(failure(PromptDecision.Manual) is ManualEntryRequested)
        assertTrue(failure(PromptDecision.Unavailable) is BiometricUnavailable)
        val cancelled = CompletableDeferred<PromptDecision>().also { it.cancel() }
        assertTrue(runCatching { awaitBiometricResult(cancelled, foreground) { true } }
            .exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test fun manualOnlyEntryClearsRejectedDuplicateAndCancelledInput() {
        val input = EntryInput(PassphraseEntry(server, local = false, canSave = false, replaces = false))
        val rejected = byteArrayOf(1)
        input.accept(rejected, true)
        assertArrayEquals(ByteArray(1), rejected)
        assertFalse(input.choice.isCompleted)
        val accepted = byteArrayOf(2)
        input.accept(accepted, false)
        val duplicate = byteArrayOf(3)
        input.accept(duplicate, false)
        assertArrayEquals(ByteArray(1), duplicate)
        assertSame(accepted, input.bytes)
        input.clear()
        assertNull(input.bytes)
        assertArrayEquals(ByteArray(1), accepted)
        val late = byteArrayOf(4)
        input.accept(late, false)
        assertArrayEquals(ByteArray(1), late)
    }
}
