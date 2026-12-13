package org.peerunlock.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.peerunlock_mobile.ClientException

@RunWith(AndroidJUnit4::class)
class HistoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "history-" + UUID.randomUUID()
    private val file = File(context.noBackupFilesDir, name)

    @After fun cleanup() { SQLiteDatabase.deleteDatabase(file) }

    @Test fun securityErrorsLeaveTheDurableOutcomeAndTimestampIntact() {
        val server = SavedServer("test", "Test", "ab".repeat(32), null)
        ServerStore(context, name).use { db ->
            db.save(null, server, false)
            db.setHistory(server, UnlockHistory(UnlockResult.Unconfirmed, 123))
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        var elapsed = 0L
        var failure: ClientException? = null
        val checks = StatusChecks(scope, read = { failure?.let { throw it }; ServerStatus.Awaiting },
            failure = ::statusFailure, elapsed = { elapsed })
        try {
            checks.reconcile(listOf(server), true, null)
            for (error in listOf(ClientException.Unauthorized("test"), ClientException.IdentityVerification("test"),
                    ClientException.KeyExchange("test"), ClientException.InvalidResponse("test"))) {
                failure = error
                elapsed += 2000
                checks.refresh(server.key)
                ServerStore(context, name).use { db ->
                    val history = db.history().getValue(server.key)
                    val row = ServerRowState(server, checks[server.key], history)
                    assertTrue(row.status is ServerStatus.Error)
                    assertNull(row.awaitingPeriod)
                    assertSame(UnlockResult.Unconfirmed, history.result)
                    assertEquals(123L, history.at)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun outcomeSurvivesReopenAndBelongsOnlyToItsEnrollment() {
        val server = SavedServer("a", "Lab", "01".repeat(32), null)
        val renamed = server.copy(name = "Other", direct = "127.0.0.1:1234")
        val changed = renamed.copy(pin = "02".repeat(32))
        val observed = uniffi.peerunlock_mobile.UnlockOutcome.OBSERVED_UNLOCKED
        ServerStore(context, name).use { db ->
            db.save(null, server, false)
            assertTrue(db.history().isEmpty())
            db.setHistory(server, UnlockHistory(UnlockResult.Reported(observed), 42))
        }
        ServerStore(context, name).use { db ->
            db.save(server, renamed, false)
            val success = db.history().getValue(server.key)
            assertEquals(42L, success.at)
            assertEquals(observed, success.result.native)
            val restarted = ServerRowState(renamed, null, success)
            assertSame(ServerStatus.Unknown, restarted.status)
            assertNull(restarted.checkedAt)
            assertNull(restarted.awaitingPeriod)
            assertTrue(restarted.showRecentSuccess(60_041))
            assertFalse(restarted.showRecentSuccess(60_042))
            // Simulate process death after the durable pre-submission write.
            db.setHistory(renamed, UnlockHistory(UnlockResult.Unconfirmed, 73))
        }
        ServerStore(context, name).use { db ->
            val interrupted = db.history().getValue(server.key)
            assertEquals(73L, interrupted.at)
            assertSame(UnlockResult.Unconfirmed, interrupted.result)
            db.save(renamed, changed, true)
            assertTrue(db.history().isEmpty())
            assertThrows(IllegalStateException::class.java) { db.setHistory(renamed, interrupted) }
            db.setHistory(changed, interrupted)
            db.remove(changed)
            db.save(null, server, false)
            assertTrue(db.history().isEmpty())
        }
    }

    @Test fun legacyPendingTargetImportsOnlyDuringUpgradeAndOnlyForTheExactPin() {
        val pin = "ab".repeat(32)
        val server = SavedServer("a", "Lab", pin, null)
        for (markerPin in listOf("cd".repeat(32), pin)) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE servers (id TEXT PRIMARY KEY, name TEXT NOT NULL, pin TEXT NOT NULL, direct TEXT)")
                db.execSQL("INSERT INTO servers VALUES(?,?,?,NULL)", arrayOf(server.key, server.name, pin))
                db.version = 2
            }
            val marker = listOf(server.key, markerPin)
            ServerStore(context, name, marker).use { db ->
                assertEquals(markerPin == pin, db.history()[server.key]?.result == UnlockResult.Unconfirmed)
                db.remove(server)
                db.save(null, server, false)
            }
            ServerStore(context, name, marker).use { assertTrue(it.history().isEmpty()) }
            SQLiteDatabase.deleteDatabase(file)
        }
    }
}
