package org.peerunlock.android

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal val View.secure get() = (layoutParams as LayoutParams).flags and LayoutParams.FLAG_SECURE != 0

// The IME and platform biometric prompt own windows in other processes.
internal fun MainActivity.dialogWindows() = WindowInspector.getGlobalWindowViews().filter {
    val type = (it.layoutParams as? LayoutParams)?.type
    it !== window.decorView && it.isAttachedToWindow &&
        type in LayoutParams.FIRST_APPLICATION_WINDOW..LayoutParams.LAST_APPLICATION_WINDOW
}

internal fun ActivityScenario<MainActivity>.await(description: String, ready: (MainActivity) -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 5_000
    do {
        var done = false
        onActivity { done = ready(it) }
        if (done) return
        SystemClock.sleep(16)
    } while (SystemClock.uptimeMillis() < deadline)
    fail("Timed out waiting for $description")
}

@RunWith(AndroidJUnit4::class)
class ScreenshotScopeTest : EmptyInstallationActivityTest() {
    private val MainActivity.model get() = ViewModelProvider(this)[PeerModel::class.java]

    @Test fun onlyThePassphraseWindowIsSecureAcrossDismissalAndLifecycleChanges() {
        val server = SavedServer("scope-test", "Disposable server", "ab".repeat(32), null)
        ActivityScenario.launch(MainActivity::class.java).use { host ->
            host.await("activity ready") { !it.model.loading && it.ready() }

            fun showPublicDialog(dialog: ListDialog) {
                host.onActivity { it.model.showDialog(dialog) }
                host.await("public dialog") { it.dialogWindows().size == 1 && it.model.dialog === dialog }
                host.onActivity { activity ->
                    assertFalse(activity.window.decorView.secure)
                    assertFalse(activity.dialogWindows().single().secure)
                }
            }

            fun openEntry(): SecretField {
                showPublicDialog(ListDialog.Editor(server))
                host.onActivity { activity ->
                    activity.model.manage(activity, server, disable = false)
                    assertTrue(activity.model.working)
                    assertFalse("Sensitive-operation admission secured the list", activity.window.decorView.secure)
                }
                var input: SecretField? = null
                host.await("attached passphrase field") { activity ->
                    val dialog = activity.dialogWindows().singleOrNull() as? ViewGroup
                        ?: return@await false
                    val field = dialog.descendants.filterIsInstance<SecretField>().firstOrNull()
                        ?: return@await false
                    assertTrue("Passphrase dialog allows capture", dialog.secure)
                    assertFalse(activity.window.decorView.secure)
                    field.setText("disposable")
                    input = field
                    true
                }
                return checkNotNull(input)
            }

            fun expectClosed(field: SecretField) {
                host.await("entry closed and host resumed") {
                    it.ready() && !it.model.working && it.model.entry == null &&
                        !field.isAttachedToWindow && it.dialogWindows().isEmpty()
                }
                host.onActivity {
                    assertEquals(0, field.length())
                    assertFalse(it.window.decorView.secure)
                }
            }

            // Start from a settled, empty list, including hosts without biometric hardware.
            host.onActivity { it.model.showDialog(null) }
            host.await("list") { it.dialogWindows().isEmpty() }
            val dismissed = openEntry()
            host.onActivity { it.model.dismissEntry(checkNotNull(it.model.entry)) }
            expectClosed(dismissed)

            showPublicDialog(ListDialog.Identity)
            host.onActivity { it.model.showDialog(null) }
            host.await("return from identity") { it.dialogWindows().isEmpty() }

            val cancelled = openEntry()
            host.moveToState(Lifecycle.State.CREATED)
            host.moveToState(Lifecycle.State.RESUMED)
            expectClosed(cancelled)

            val rotated = openEntry()
            host.recreate()
            expectClosed(rotated)
            showPublicDialog(ListDialog.Editor(null))
        }
    }
}
