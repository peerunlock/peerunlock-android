package org.peerunlock.android

import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerRowPressTest : SyntheticServerActivityTest() {
    private fun SemanticsNode.rowWithAction(label: String): SemanticsNode? =
        if (config.getOrNull(SemanticsActions.OnClick)?.label == label) this
        else children.firstNotNullOfOrNull { it.rowWithAction(label) }

    @Test fun heldRefreshPressCannotAcquireUnlockOnRelease() {
        launchHost().use { host ->
            val server = SavedServer("row", "A long enrollment name that wraps on a narrow display", "ab".repeat(32), null)
            val history = UnlockHistory(UnlockResult.Unconfirmed, 0)
            val clock = mutableStateOf(120_000L)
            val reply = CompletableDeferred<ServerStatus>()
            lateinit var view: ComposeView
            lateinit var checks: StatusChecks
            var unlocks = 0
            var unlockIntents = 0
            host.onActivity { activity ->
                checks = StatusChecks(activity.lifecycleScope, read = { reply.await() },
                    failure = ::statusFailure, elapsed = SystemClock::elapsedRealtime, now = { 112_000 })
                checks.reconcile(listOf(server), true, null)
                view = ComposeView(activity)
                activity.setContentView(view)
                view.setContent {
                    val density = Density(LocalDensity.current.density, 1.8f)
                    val config = LocalViewConfiguration.current
                    // Keep a slow test device from turning the held press into a long press.
                    val gestures = remember(config) {
                        object : ViewConfiguration by config { override val longPressTimeoutMillis = 10_000L }
                    }
                    CompositionLocalProvider(LocalDensity provides density, LocalViewConfiguration provides gestures) {
                        Box(Modifier.wrapContentSize(Alignment.TopStart).width(260.dp)) {
                            ServerRow(ServerRowState(server, checks[server.key], history), clock, true, false, {},
                                onTap = { intent ->
                                    if (intent != null) unlockIntents++
                                    checks.tap(server, intent) { unlocks++ }
                                }, details = {}, remove = {})
                        }
                    }
                }
            }

            fun awaitAction(label: String): Rect {
                val until = SystemClock.uptimeMillis() + 5000
                do {
                    var bounds: Rect? = null
                    host.onActivity {
                        val root = view.getChildAt(0) as? RootForTest
                        val row = root?.semanticsOwner?.rootSemanticsNode?.rowWithAction(label)
                        if (row != null && !row.boundsInRoot.isEmpty) {
                            val text = row.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                            assertTrue(server.name in text)
                            assertTrue("Last unlock: Unconfirmed · 2m ago" in text)
                            if (label == "Unlock") {
                                assertTrue("Awaiting unlock" in text)
                                assertTrue("Last status check, 8s ago" in
                                    row.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty())
                            }
                            bounds = row.boundsInRoot
                        }
                    }
                    bounds?.let { return it }
                    SystemClock.sleep(16)
                } while (SystemClock.uptimeMillis() < until)
                throw AssertionError("Row never presented the $label action")
            }

            var downTime = 0L
            fun touch(action: Int, point: Offset) = host.onActivity {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) downTime = now
                val event = MotionEvent.obtain(downTime, now, action, point.x, point.y, 0)
                try {
                    val handled = view.dispatchTouchEvent(event)
                    if (action == MotionEvent.ACTION_DOWN) assertTrue(handled)
                } finally { event.recycle() }
            }

            val original = awaitAction("Check status").center
            touch(MotionEvent.ACTION_DOWN, original)
            host.onActivity { reply.complete(ServerStatus.Awaiting) }
            val current = awaitAction("Unlock")
            assertTrue(current.contains(original))
            touch(MotionEvent.ACTION_UP, original)
            host.onActivity { assertEquals(0, unlockIntents) }
            touch(MotionEvent.ACTION_DOWN, current.center)
            touch(MotionEvent.ACTION_UP, current.center)
            host.onActivity {
                assertEquals(1, unlockIntents)
                assertEquals(1, unlocks)
            }
        }
    }
}
