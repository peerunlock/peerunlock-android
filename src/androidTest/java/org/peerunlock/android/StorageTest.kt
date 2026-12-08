package org.peerunlock.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.util.UUID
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
