package org.peerunlock.android

import android.content.BroadcastReceiver
import android.content.Intent
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.NoHandle
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.Server
import uniffi.peerunlock_mobile.UnlockOutcome

@RunWith(AndroidJUnit4::class)
class ForegroundProgressTest : EmptyInstallationActivityTest() {
    private val MainActivity.model get() = ViewModelProvider(this)[PeerModel::class.java]
    private val server = SavedServer("progress-test", "Lab server", "ac".repeat(32), null)
    private val checking = OperationProgress(server.name, "Checking for an unlock request…")
    private val fresh = CompletableDeferred<Unit>()
    private val allowSubmission = CompletableDeferred<Unit>()
    private val reply = CompletableDeferred<UnlockOutcome>()
    private var submissions = 0
    private var authorizationValid = true
    private val manualBytes = byteArrayOf(1)

    // Supply a gated status and a handle-free UniFFI session inside the real sensitive
    // job. Keep these entry points private in production. The fake never contacts a peer.
    private fun start(activity: MainActivity, savedCredential: Boolean = false) {
        val model = activity.model
        fun method(name: String) = PeerModel::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        val session = object : ClientSession(NoHandle) {
            override suspend fun unlock(server: Server, requestId: ByteArray, passphrase: ByteArray): UnlockOutcome {
                submissions++
                return reply.await()
            }
        }
        val block: suspend () -> Unit = {
            val check = checkNotNull(model.unlock.begin(server))
            method("setProgress").invoke(model, checking)
            fresh.await()
            model.unlock.checked(check, RequestStatus.Awaiting(ByteArray(16)))
            method("setProgress").invoke(model, null)
            val prompt = model.unlock.step as UnlockStep.Prompt
            val input = EntryInput(prompt.manualEntry(replaces = false, canSave = false))
            try {
                // The saved path models a completed foreground fingerprint authorization.
                val bytes = if (savedCredential) byteArrayOf(1) else {
                    suspendCoroutineUninterceptedOrReturn<Boolean> { method("readEntry").invoke(model, input, it) }
                    checkNotNull(input.bytes)
                }
                allowSubmission.await()
                val authorized = { authorizationValid && model.progress == null && activity.hasWindowFocus() && activity.ready() }
                suspendCoroutineUninterceptedOrReturn<ManualFallback?> { continuation ->
                    method("submitChecked").invoke(model, activity, session, prompt,
                        bytes, savedCredential, authorized, continuation)
                }
            } finally {
                input.clear()
            }
        }
        method("runSensitive").invoke(model, activity, server, block)
    }

    private fun SemanticsNode.nodes(): Sequence<SemanticsNode> = sequence {
        yield(this@nodes)
        children.forEach { yieldAll(it.nodes()) }
    }

    private fun ViewGroup.nodes() = descendants.filterIsInstance<RootForTest>().firstOrNull()
        ?.semanticsOwner?.rootSemanticsNode?.nodes().orEmpty()

    private fun ActivityScenario<MainActivity>.progressDialog(message: String, action: String, enabled: Boolean = true): ComponentDialog {
        lateinit var dialog: ComponentDialog
        await(message) { activity ->
            val decor = activity.dialogWindows().singleOrNull() as? ViewGroup ?: return@await false
            val nodes = decor.nodes().toList()
            val text = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            if (message !in text || action !in text) return@await false
            assertTrue((if (action == "Stop waiting") "Unlocking ${server.name}" else server.name) in text)
            assertTrue(nodes.any {
                it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
            })
            val button = nodes.single { SemanticsActions.OnClick in it.config }
            assertEquals(enabled, SemanticsProperties.Disabled !in button.config)
            assertFalse(decor.secure)
            assertFalse(activity.window.decorView.secure)
            dialog = decor.findViewTreeOnBackPressedDispatcherOwner() as ComponentDialog
            true
        }
        return dialog
    }

    private fun outside(dialog: ComponentDialog) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, -100f, -100f, 0)
        try { dialog.onTouchEvent(event) } finally { event.recycle() }
    }

    private fun withServer(run: (ActivityScenario<MainActivity>, ServerStore) -> Unit) {
        ServerStore(ApplicationProvider.getApplicationContext()).use { db ->
            db.save(null, server, false)
            try {
                ActivityScenario.launch(MainActivity::class.java).use { host ->
                    host.await("resumed list") { !it.model.loading && it.ready() }
                    host.onActivity { it.model.showDialog(null) }
                    host.await("list focus") { it.dialogWindows().isEmpty() && it.hasWindowFocus() }
                    run(host, db)
                }
            } finally {
                reply.complete(UnlockOutcome.DELIVERY_UNCONFIRMED)
                db.remove(server)
            }
        }
    }

    private fun openEntryAndReturnFocus(host: ActivityScenario<MainActivity>) {
        host.onActivity(::start)
        host.progressDialog(checking.message, "Cancel")
        fresh.complete(Unit)
        host.await("protected manual entry") { activity ->
            val decor = activity.dialogWindows().singleOrNull() as? ViewGroup ?: return@await false
            if (!decor.descendants.any { it is SecretField }) return@await false
            assertTrue(decor.secure)
            assertFalse(activity.window.decorView.secure)
            val request = checkNotNull(activity.model.entry)
            activity.model.cancelProgress(checking)
            assertSame(request, activity.model.entry)
            activity.model.enter(activity, request, manualBytes, save = false)
            true
        }
        host.await("authorization handoff") { it.model.working && it.dialogWindows().isEmpty() && it.hasWindowFocus() }
    }

    @Test fun backDuringPreSubmissionWritePreventsDelivery() = withServer { host, db ->
        openEntryAndReturnFocus(host)
        // Keep the marker write pending until Back reaches the Activity.
        db.writableDatabase.beginTransaction()
        try {
            allowSubmission.complete(Unit)
            host.await("pre-submission write") { it.model.unlock.step is UnlockStep.Sending }
            host.onActivity {
                assertNull(it.model.progress)
                it.onBackPressedDispatcher.onBackPressed()
                assertTrue(it.model.cancelling)
                assertTrue(it.model.working)
            }
        } finally {
            db.writableDatabase.endTransaction()
        }
        host.await("pre-submission cancellation") { !it.model.working }
        assertEquals(0, submissions)
        assertNull(db.history()[server.key])
    }

    @Test fun expiredAuthorizationDuringMarkerWriteWipesInputWithoutDelivering() = withServer { host, db ->
        openEntryAndReturnFocus(host)
        db.writableDatabase.beginTransaction()
        try {
            allowSubmission.complete(Unit)
            host.await("pending marker write") { it.model.unlock.step is UnlockStep.Sending }
            host.onActivity {
                assertArrayEquals(byteArrayOf(1), manualBytes)
                authorizationValid = false
            }
        } finally {
            db.writableDatabase.endTransaction()
        }
        host.await("invalidated authorization") { !it.model.working }
        assertArrayEquals(ByteArray(1), manualBytes)
        assertEquals(0, submissions)
        assertNull(db.history()[server.key])
    }

    @Test fun backCancelsVerificationAndOnlyNativeSettlementReleasesSubmission() = withServer { host, db ->
        host.onActivity(::start)
        val verification = host.progressDialog(checking.message, "Cancel")
        host.onActivity {
            outside(verification)
            assertTrue(it.model.working)
            verification.onBackPressedDispatcher.onBackPressed()
        }
        host.await("verification cancelled") { !it.model.working && it.dialogWindows().isEmpty() }
        assertEquals(0, submissions)
        assertNull(db.history()[server.key])

        openEntryAndReturnFocus(host)
        allowSubmission.complete(Unit)
        val waiting = host.progressDialog("Waiting for the unlock result…", "Stop waiting")
        assertArrayEquals(ByteArray(1), manualBytes)
        host.onActivity { activity ->
            val model = activity.model
            val list = (activity.window.decorView as ViewGroup).nodes().toList()
            val text = list.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue(server.name in text)
            assertTrue("Last unlock: None" in text)
            assertFalse("Stop waiting" in text)
            assertFalse(list.any { it.config.getOrNull(SemanticsActions.OnClick)?.label in listOf("Check status", "Unlock") })
            outside(waiting)
            waiting.onBackPressedDispatcher.onBackPressed()
            model.cancelProgress(checking) // Late input from verification.
            model.showDialog(ListDialog.Identity)
            assertNull(model.dialog)
            assertFalse(model.cancelling)
            assertEquals(1, submissions)
            val button = (waiting.window!!.decorView as ViewGroup).nodes().single { SemanticsActions.OnClick in it.config }
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(model.cancelling)
            assertTrue(model.working)
            assertNull(model.unlock.begin(server))
        }
        assertSame(waiting, host.progressDialog("Stopping the wait…", "Stop waiting", enabled = false))
        host.recreate()
        host.progressDialog("Stopping the wait…", "Stop waiting", enabled = false)
        reply.complete(UnlockOutcome.OBSERVED_UNLOCKED)
        host.await("native result and dismissal") { !it.model.working && it.dialogWindows().isEmpty() }
        host.onActivity {
            assertEquals(1, submissions)
            assertSame(UnlockStep.Idle, it.model.unlock.step)
            assertEquals(UnlockOutcome.OBSERVED_UNLOCKED, it.model.row(server).history?.result?.native)
        }
        assertEquals(UnlockOutcome.OBSERVED_UNLOCKED, db.history()[server.key]?.result?.native)
    }

    private fun MainActivity.installChecks(checks: StatusChecks): NetworkConfig {
        model.background()
        // Exercise production reconciliation without creating a private identity or dialing.
        val type = PeerModel::class.java
        type.getDeclaredField("checks").apply { isAccessible = true }.set(model, checks)
        type.getDeclaredMethod("setPublicId", String::class.java).apply { isAccessible = true }.invoke(model, "cd".repeat(32))
        type.getDeclaredMethod("setIdentityError", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(model, false)
        val manager = getSystemService(ConnectivityManager::class.java)
        val config = manager.activeNetwork?.let { network ->
            manager.getLinkProperties(network)?.let { NetworkConfig(network, it) }
        } ?: NetworkConfig(Network.fromNetworkHandle(0x1cafed00dL), LinkProperties())
        model.environment(config)
        return config
    }

    @Test fun promptPauseWarmReturnNetworkChangeLockAndGraceExpiry() = withServer { host, _ ->
        val pool = PeerModel::class.java.getDeclaredField("pollSessions").apply { isAccessible = true }
        val prompt = MainActivity::class.java.getDeclaredField("promptOwner").apply { isAccessible = true }
        val receiver = MainActivity::class.java.getDeclaredField("screenOff").apply { isAccessible = true }
        var reads = 0
        lateinit var first: NetworkSessions
        lateinit var initial: NetworkConfig
        lateinit var presented: Any
        lateinit var checks: StatusChecks
        host.onActivity { activity ->
            checks = StatusChecks(activity.model.viewModelScope, read = {
                if (++reads == 1) ServerStatus.Awaiting else kotlinx.coroutines.awaitCancellation()
            }, failure = ::statusFailure, elapsed = SystemClock::elapsedRealtime)
            initial = activity.installChecks(checks)
            first = pool.get(activity.model) as NetworkSessions
            presented = checkNotNull(activity.model.row(server).awaitingPeriod)
            prompt.set(activity, CompletableDeferred<PromptDecision>())
        }
        host.moveToState(Lifecycle.State.STARTED)
        host.moveToState(Lifecycle.State.RESUMED)
        host.onActivity { activity ->
            prompt.set(activity, null)
            val model = activity.model
            assertSame(presented, model.row(server).awaitingPeriod)
            assertEquals(1, reads)
            model.background()
            model.background() // Stop following pause must not extend the grace period.
            assertNull(model.row(server).progress)
            model.environment(initial)
            assertSame(first, pool.get(model))
            assertEquals(2, reads)
            val fresh = model.row(server)
            assertSame(ServerStatus.Unknown, fresh.status)
            assertNull(fresh.checkedAt)
            assertNull(fresh.observedSince)
            assertNull(fresh.awaitingPeriod)
            assertNotNull(fresh.progress)
            checks[server.key]!!.publish(ServerStatus.Awaiting, 123)
            val changed = NetworkConfig(initial.network, LinkProperties().apply {
                interfaceName = "disposable0"
            })
            model.environment(changed)
            assertNotSame(first, pool.get(model))
            assertSame(ServerStatus.Unknown, model.row(server).status)
            assertNull(model.row(server).observedSince)
            assertNull(model.row(server).checkedAt)
            assertNull(model.row(server).awaitingPeriod)
            model.environment(changed)
            assertEquals(3, reads)
            model.background()
            (receiver.get(activity) as BroadcastReceiver).onReceive(activity, Intent(Intent.ACTION_SCREEN_OFF))
            assertNull(pool.get(model))
            model.environment(initial)
            assertEquals(4, reads)
            first = pool.get(model) as NetworkSessions
        }
        val leaving = SystemClock.elapsedRealtime()
        host.moveToState(Lifecycle.State.CREATED)
        host.await("retirement after background grace") { pool.get(it.model) == null }
        assertTrue(SystemClock.elapsedRealtime() - leaving >= 2000)
        host.moveToState(Lifecycle.State.RESUMED)
        host.onActivity {
            if (pool.get(it.model) == null) it.model.environment(initial)
            assertNotNull(pool.get(it.model))
            assertNotSame(first, pool.get(it.model))
            assertTrue(reads >= 5)
            assertNotNull(it.model.row(server).progress)
        }
    }

    @Test fun successfulSavedSubmissionResumesItsCheckerAndPublishesDaemonLoss() = withServer { host, db ->
        db.insertCredential(server, Envelope(ByteArray(12), ByteArray(17)))
        lateinit var offlineConfig: NetworkConfig
        val wall = System.currentTimeMillis() - 180_000
        var elapsed = 0L
        var tick = CompletableDeferred<Unit>()
        var reads = 0
        lateinit var checks: StatusChecks
        host.onActivity { activity ->
            val model = activity.model
            checks = StatusChecks(model.viewModelScope, read = {
                when (++reads) {
                    1 -> ServerStatus.Awaiting
                    2 -> ServerStatus.NotAwaiting
                    else -> throw ClientException.TimedOut("daemon offline")
                }
            }, failure = ::statusFailure, elapsed = { elapsed }, now = { wall + elapsed }, sleep = { tick.await() })
            offlineConfig = activity.installChecks(checks)
            assertEquals(1, reads)
            start(activity, savedCredential = true)
            assertNull(checks[server.key]?.owner)
            fresh.complete(Unit)
            allowSubmission.complete(Unit)
        }
        host.progressDialog("Waiting for the unlock result…", "Stop waiting")
        reply.complete(UnlockOutcome.OBSERVED_UNLOCKED)
        host.await("target checker resumed") { !it.model.working && reads == 2 }
        fun visible(label: String) = host.await("$label and current check age") { activity ->
            val nodes = (activity.window.decorView as ViewGroup).nodes().toList()
            val at = activity.model.row(server).observedSince ?: return@await false
            val age = "Status first observed, ${relativeTime(at, System.currentTimeMillis())}"
            nodes.any {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
            } && nodes.any { age in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        }
        visible("No pending unlock")
        val success = db.history().getValue(server.key)
        assertEquals(UnlockOutcome.OBSERVED_UNLOCKED, success.result.native)
        assertEquals(true, db.verification(server.key))
        repeat(3) { i ->
            host.onActivity {
                elapsed += 30_000
                val due = tick
                tick = CompletableDeferred()
                due.complete(Unit)
                assertEquals(i + 3, reads)
                assertEquals(wall + elapsed, it.model.row(server).checkedAt)
                assertEquals(wall + 30_000, it.model.row(server).observedSince)
            }
            visible("Unreachable")
        }
        for (state in listOf(Lifecycle.State.STARTED, Lifecycle.State.CREATED)) {
            host.moveToState(state)
            host.onActivity {
                assertNull(checks[server.key]?.owner)
                assertNull(it.model.row(server).observedSince)
                assertNull(it.model.row(server).checkedAt)
                assertEquals(success.at, it.model.row(server).history?.at)
                elapsed += 30_000
            }
            host.moveToState(Lifecycle.State.RESUMED)
            host.onActivity {
                // An offline test host supplies the link-properties event explicitly.
                if (checks[server.key]?.owner == null) it.model.environment(offlineConfig)
                assertEquals(wall + elapsed, it.model.row(server).checkedAt)
                elapsed += 2000
                it.model.tap(it, server, null)
                assertEquals(wall + elapsed, it.model.row(server).checkedAt)
                assertEquals(success.at, it.model.row(server).history?.at)
            }
            visible("Unreachable")
        }
        assertEquals(1, submissions)
    }
}
