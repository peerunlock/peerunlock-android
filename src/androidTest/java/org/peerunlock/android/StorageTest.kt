package org.peerunlock.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.util.UUID
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.KeyGenerator
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "disposable-" + UUID.randomUUID()
    private val file = File(context.noBackupFilesDir, name)
    private val store get() = IdentityStore(context, name)
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @After fun cleanup() {
        keys().apply { if (containsAlias(name)) deleteEntry(name) }
        SQLiteDatabase.deleteDatabase(file)
    }

    @Test fun stableEncryptedIdentitySurvivesReopenAndRejectsTampering() {
        assertNull(store.publicIdentity())
        val id = store.create()
        val envelope = file.readBytes()
        assertEquals(60, envelope.size)
        assertEquals(id, store.publicIdentity())
        assertTrue(runCatching { store.create() }.isFailure)
        envelope[envelope.lastIndex] = (envelope.last().toInt() xor 1).toByte()
        file.writeBytes(envelope)
        assertTrue(runCatching { store.publicIdentity() }.isFailure)
        assertTrue(runCatching { store.create() }.isFailure)
        assertArrayEquals(envelope, file.readBytes())
    }

    @Test fun missingKeyPreservesTheEncryptedSeed() {
        store.create()
        val envelope = file.readBytes()
        keys().deleteEntry(name)
        assertTrue(runCatching { store.publicIdentity() }.isFailure)
        assertTrue(runCatching { store.create() }.isFailure)
        assertArrayEquals(envelope, file.readBytes())
    }

    @Test fun missingSeedPreservesTheKeystoreEntry() {
        store.create()
        assertTrue(file.delete())
        assertTrue(runCatching { store.publicIdentity() }.isFailure)
        assertTrue(runCatching { store.create() }.isFailure)
        assertTrue(keys().containsAlias(name))
        assertFalse(file.exists())
    }

    @Test fun v1UpgradePreservesIdentityAndServersAndBindsCredentialToPin() {
        val identity = IdentityStore(context, name + "-identity")
        try {
            val publicId = identity.create()
            val first = SavedServer("a", "Lab", "01".repeat(32), null)
            val second = first.copy(key = "b")
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE servers (id TEXT PRIMARY KEY, name TEXT NOT NULL, pin TEXT NOT NULL, direct TEXT)")
                for (server in listOf(first, second)) {
                    db.execSQL("INSERT INTO servers VALUES(?,?,?,NULL)", arrayOf(server.key, server.name, server.pin))
                }
                db.version = 1
            }
            ServerStore(context, name).use { db ->
                assertEquals(listOf(first, second), db.list())
                assertTrue(db.credentialStates().isEmpty())
                val envelope = Envelope(ByteArray(12), ByteArray(17))
                db.insertCredential(first, envelope)
                db.insertCredential(second, envelope)
                db.verifyCredential(first.key)
                val renamed = first.copy(name = "Renamed", direct = "127.0.0.1:1234")
                db.save(first, renamed, false)
                assertEquals(true, db.verification(first.key))
                assertArrayEquals(envelope.ciphertext, db.envelope(first.key).ciphertext)
                db.save(renamed, renamed.copy(pin = "02".repeat(32)), true)
                assertNull(db.verification(first.key))
                assertTrue(runCatching { db.insertCredential(first, envelope) }.isFailure)
                assertEquals(false, db.verification(second.key))
                db.remove(second)
                assertTrue(db.credentialStates().isEmpty())
            }
            assertEquals(publicId, identity.publicIdentity())
        } finally {
            keys().deleteEntry(name + "-identity")
            File(context.noBackupFilesDir, name + "-identity").delete()
        }
    }

    @Test fun unauthenticatedKeyIsRejectedAndTestNamespaceSweepIsIsolated() {
        val prefix = name + ".keys."
        val disk = DiskKeys(prefix)
        val alias = prefix + "orphan"
        val envelope = Envelope(ByteArray(12), ByteArray(17))
        try {
            val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
            gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            gen.generateKey()
            assertTrue(runCatching { disk.prepareUnlock("orphan", envelope) }.exceptionOrNull() is IneligibleDiskKey)
            disk.sweep(setOf("orphan"))
            assertTrue(keys().containsAlias(alias))
            disk.sweep(emptySet())
            assertFalse(keys().containsAlias(alias))
            disk.remove("orphan")
        } finally { keys().deleteEntry(alias) }
    }

    @Test fun admittedDisposableHardwareKeyRequiresAuthorizationBeforeEncryption() {
        assumeTrue(biometricAvailable(context))
        val disk = DiskKeys(name + ".auth.")
        try {
            // Admission may fail on hardware that cannot establish the required policy.
            // Devices selected for this positive qualification must support hardware enforcement.
            val cipher = try {
                disk.generate("test")
            } catch (failure: IneligibleDiskKey) {
                assumeNoException("Device does not report the required hardware key properties", failure)
                return
            }
            assertNull(keys().getKey(name + ".auth.test", null).format)
            assertTrue(runCatching {
                cipher.updateAAD(byteArrayOf(1))
                cipher.doFinal(byteArrayOf(2))
            }.isFailure)
        } finally { disk.remove("test") }
    }

    @Test fun persistedPinRequiresExplicitReplacement() {
        val initial = SavedServer("test", "Lab", "01".repeat(32), null)
        ServerStore(context, name).use { it.save(null, initial, false) }
        ServerStore(context, name).use { db ->
            assertEquals(initial, db.list().single())
            val renamed = initial.copy(name = "Disposable", direct = "[::1]:61212")
            db.save(initial, renamed, false)
            val changed = renamed.copy(pin = "02".repeat(32))
            assertTrue(runCatching { db.save(renamed, changed, false) }.isFailure)
            assertEquals(renamed, db.list().single())
            db.save(renamed, changed, true)
            assertTrue(runCatching { db.save(initial, initial, false) }.isFailure)
            assertTrue(runCatching { db.remove(renamed) }.isFailure)
            assertEquals(changed, db.list().single())
            db.remove(changed)
            assertTrue(db.list().isEmpty())
        }
    }
}
