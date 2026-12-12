package org.peerunlock.android

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.awaitCancellation
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.MonitoringInstrumentation
import androidx.test.runner.intercepting.InterceptingActivityFactory
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

abstract class SyntheticServerActivityTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation() as MonitoringInstrumentation

    // Use the existing manifest entry as a window for synthetic rows. Launching
    // PeerModel here would open the device's enrollment database and polling pool.
    @Before fun installEmptyHost() {
        runner.interceptActivityUsing(object : InterceptingActivityFactory {
            override fun shouldIntercept(loader: ClassLoader, name: String, intent: Intent) =
                name == MainActivity::class.java.name
            override fun create(loader: ClassLoader, name: String, intent: Intent) = ComponentActivity()
        })
    }

    @After fun restoreFactory() = runner.useDefaultInterceptingActivityFactory()

    protected fun launchHost() =
        ActivityScenario.launch<ComponentActivity>(Intent(runner.targetContext, MainActivity::class.java))
}

@RunWith(AndroidJUnit4::class)
class PullRefreshTest : SyntheticServerActivityTest() {
    @Test fun releasedAndCancelledGesturesHideTheRenderedIndicator() {
        launchHost().use { host ->
            lateinit var view: ComposeView
            val enabled = mutableStateOf(true)
            var releases = 0
            var reads = 0
            var blockRead = false
            var elapsed = 0L
            lateinit var checks: StatusChecks
            host.onActivity { activity ->
                checks = StatusChecks(activity.lifecycleScope, read = {
                    reads++
                    if (blockRead) awaitCancellation()
                    ServerStatus.NotAwaiting
                }, failure = ::statusFailure, elapsed = { elapsed })
                checks.reconcile(listOf(SavedServer("test", "Test", "ab".repeat(32), null)), true, null)
                view = ComposeView(activity)
                activity.setContentView(view)
                view.setContent {
                    ServerPullRefresh(enabled.value, { releases++; checks.refreshAll() }, Modifier.fillMaxSize().background(Color.White)) {
                        LazyColumn(Modifier.fillMaxSize()) { item { Spacer(Modifier.height(1200.dp)) } }
                    }
                }
            }

            fun awaitInk(visible: Boolean) {
                val deadline = SystemClock.uptimeMillis() + 5000
                do {
                    var matches = false
                    host.onActivity {
                        if (view.width == 0 || view.height == 0) return@onActivity
                        val height = minOf(view.height, (180 * view.resources.displayMetrics.density).toInt())
                        val bitmap = Bitmap.createBitmap(view.width, height, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(bitmap))
                        val pixels = IntArray(bitmap.width * height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, height)
                        bitmap.recycle()
                        matches = pixels.first() == android.graphics.Color.WHITE &&
                            pixels.any { it != android.graphics.Color.WHITE } == visible
                    }
                    if (matches) return
                    SystemClock.sleep(16)
                } while (SystemClock.uptimeMillis() < deadline)
                fail("Expected pull indicator visible=$visible")
            }

            var downTime = 0L
            fun touch(action: Int, yDp: Float) = host.onActivity {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) downTime = now
                val event = MotionEvent.obtain(downTime, now, action, view.width / 2f,
                    yDp * view.resources.displayMetrics.density, 0)
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }

            fun drag(to: Float) {
                touch(MotionEvent.ACTION_DOWN, 8f)
                touch(MotionEvent.ACTION_MOVE, 32f)
                touch(MotionEvent.ACTION_MOVE, to)
                awaitInk(true)
            }

            awaitInk(false)
            drag(240f)
            touch(MotionEvent.ACTION_UP, 240f)
            awaitInk(false)
            host.onActivity {
                assertEquals(2, reads) // Initial automatic and immediately completed manual read.
                elapsed += 2000
                blockRead = true
            }
            drag(240f)
            touch(MotionEvent.ACTION_UP, 240f)
            awaitInk(false)
            host.onActivity {
                assertEquals(3, reads)
                checks.stop() // Cancel the in-flight manual read.
                elapsed += 2000
            }
            drag(240f)
            touch(MotionEvent.ACTION_UP, 240f)
            awaitInk(false)
            host.onActivity { assertEquals(3, reads) } // No checker could admit this pull.
            drag(60f)
            touch(MotionEvent.ACTION_CANCEL, 60f)
            awaitInk(false)
            drag(240f)
            host.onActivity { enabled.value = false }
            awaitInk(false)
            touch(MotionEvent.ACTION_UP, 240f)
            host.onActivity { enabled.value = true }
            awaitInk(false)
            host.onActivity { assertEquals(3, releases) }
        }
    }
}
