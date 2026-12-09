package org.peerunlock.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class StatusChecksTest {
    @Test fun slowAndSupersededResponsesDoNotBlockOtherRowsOrReplaceNewerStatus() = runBlocking {
        val checks = StatusChecks(this)
        val release = CompletableDeferred<Unit>()
        checks.refresh("slow", { error("unexpected") }) {
            withContext(NonCancellable) { release.await() }
            "old"
        }
        checks.refresh("fast", { error("unexpected") }) { "ready" }
        yield()
        assertEquals("Checking…", checks["slow"])
        assertEquals("ready", checks["fast"])
        checks.refresh("slow", { error("unexpected") }) { "new" }
        yield()
        release.complete(Unit)
        yield()
        assertEquals("new", checks["slow"])
        assertEquals("ready", checks["fast"])
    }

    @Test fun clearedCheckCannotPublishOrReportAnObsoleteError() = runBlocking {
        val checks = StatusChecks(this)
        val release = CompletableDeferred<Unit>()
        checks.refresh("edited", { error("obsolete failure") }) {
            withContext(NonCancellable) { release.await() }
            error("late")
        }
        yield()
        checks.clear()
        release.complete(Unit)
        yield()
        assertNull(checks["edited"])
    }
}
