package org.peerunlock.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

abstract class EmptyInstallationActivityTest {
    // Launching the actual PeerModel runs its normal key cleanup.
    // Run on an empty installation. Read only public enrollment metadata when deciding to skip.
    private fun emptyInstallation(context: Context): Boolean {
        val files = context.noBackupFilesDir
        if (File(files, "peerunlock.installation.v1").exists()) return false
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keys.aliases().asSequence().any {
                it == "peerunlock.installation.v1" || it.startsWith("org.peerunlock.android.disk-passphrase.")
            }) return false
        val db = File(files, "servers.db")
        return !db.exists() || SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use {
            it.version == 3 && it.rawQuery("SELECT 1 FROM servers LIMIT 1", null).use { rows -> !rows.moveToFirst() }
        }
    }

    @Before fun requireEmptyInstallation() {
        assumeTrue("Requires an empty disposable installation", emptyInstallation(ApplicationProvider.getApplicationContext()))
    }
}

@RunWith(AndroidJUnit4::class)
class ForegroundReturnTest : EmptyInstallationActivityTest() {
    @Test fun genuineReturnWithRetainedAndReplacedDefaultNetworkCallbacks() {
        val callback = MainActivity::class.java.getDeclaredField("callback").apply { isAccessible = true }
        ActivityScenario.launch(MainActivity::class.java).use { host ->
            lateinit var original: Any
            fun expect(active: Boolean, observer: (Any?) -> Unit) = host.onActivity { activity ->
                assertEquals(active, ViewModelProvider(activity)[PeerModel::class.java].foreground)
                observer(callback.get(activity))
            }
            expect(true) { original = requireNotNull(it) }
            host.moveToState(Lifecycle.State.STARTED)
            expect(false) { assertSame(original, it) }
            host.moveToState(Lifecycle.State.RESUMED)
            expect(true) { assertSame(original, it) }

            host.moveToState(Lifecycle.State.CREATED)
            expect(false) { assertNull(it) }
            host.moveToState(Lifecycle.State.RESUMED)
            expect(true) { assertNotNull(it); assertNotSame(original, it) }

            // Deliver the production receiver's event without switching off the device.
            host.onActivity { activity ->
                val field = MainActivity::class.java.getDeclaredField("screenOff").apply { isAccessible = true }
                (field.get(activity) as BroadcastReceiver).onReceive(activity, Intent(Intent.ACTION_SCREEN_OFF))
            }
            expect(false) { assertNull(it) }
        }
    }
}
