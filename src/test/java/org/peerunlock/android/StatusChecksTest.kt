package org.peerunlock.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.UnlockOutcome

class StatusChecksTest {
    private fun server(key: String) = SavedServer(key, key, "ab".repeat(32), null)
    private val unexpected: (Exception) -> ServerStatus = { throw AssertionError(it) }

    private val ordinaryResults = listOf(UnlockOutcome.NEW_REQUEST.result,
        UnlockResult(ServerStatus.NotSubmitted, "Entry cancelled before submission."), UnlockOutcome.NO_PENDING.result)

    @Test fun authenticatedChecksReplaceOrdinaryOutcomesAndKeepDetails() = runBlocking {
        var now = 0L
        val checks = StatusChecks(this, now = { now })
        for (result in ordinaryResults) {
            for (status in listOf(ServerStatus.Awaiting, ServerStatus.NotAwaiting, ServerStatus.BackendUnavailable)) {
                now = 10
                checks.recordOutcome("lab", result)
                assertSame(result.status, checks.displayedStatus("lab"))
                now = 20
                checks.record("lab", status)
                assertSame(status, checks.displayedStatus("lab"))
                assertEquals(RowTime("Last status check", 20), checks.rowTime("lab", status))
                assertEquals(result, checks.outcome("lab"))
                assertEquals(10L, checks.times("lab").outcome)
            }
        }
    }

    @Test fun ordinaryOutcomesExpireWithoutAnotherCheck() = runBlocking {
        var elapsed = 0L
        val checks = StatusChecks(this, now = { 1L }, elapsedMillis = { elapsed })
        for (result in ordinaryResults) {
            checks.recordOutcome("lab", result)
            elapsed += 59_999
            checks.expireOutcomes()
            assertSame(result.status, checks.displayedStatus("lab"))
            elapsed++
            checks.expireOutcomes()
            assertSame(ServerStatus.Unchecked, checks.displayedStatus("lab"))
            assertEquals(result, checks.outcome("lab"))
            assertEquals(1L, checks.times("lab").outcome)
        }
    }

    @Test fun currentSecurityErrorsTakePrecedenceOverUnlockOutcomes() = runBlocking {
        val checks = StatusChecks(this)
        val failures = listOf(ClientException.Unauthorized("test"), ClientException.IdentityVerification("test"),
            ClientException.KeyExchange("test"), ClientException.InvalidResponse("test"))
        val results = ordinaryResults + listOf(UnlockOutcome.OBSERVED_UNLOCKED.result, UnlockOutcome.DELIVERY_UNCONFIRMED.result)
        for (result in results) {
            for (failure in failures) {
                checks.recordOutcome("lab", result)
                val error = statusFailure(failure)
                checks.record("lab", error)
                assertTrue(error is ServerStatus.Error)
                assertEquals("Status unavailable", error.label)
                assertEquals(connectionFailure(failure), error.detail)
                assertSame(error, checks.displayedStatus("lab"))
                assertEquals(result, checks.outcome("lab"))
            }
        }
    }

    @Test fun expirationAndFreshStatusDoNotResolveUncertainDelivery() = runBlocking {
        var elapsed = 0L
        val checks = StatusChecks(this, elapsedMillis = { elapsed })
        checks.recordOutcome("lab", UnlockOutcome.DELIVERY_UNCONFIRMED.result)
        elapsed = 60_000
        checks.expireOutcomes()
        checks.record("lab", ServerStatus.Awaiting)
        assertSame(ServerStatus.Unconfirmed, checks.displayedStatus("lab"))
        assertEquals(UNCONFIRMED, checks.outcome("lab")?.detail)
    }

    @Test fun timestampsFollowTheDisplayedEventAndRetainLastSuccessForDetails() = runBlocking {
        var now = 10L
        var elapsed = 0L
        val checks = StatusChecks(this, now = { now }, elapsedMillis = { elapsed })
        val key = "lab"
        checks.record(key, ServerStatus.Awaiting)
        now = 20
        checks.recordAttempt(key)
        assertNull(checks.rowTime(key, ServerStatus.Unlocking))
        assertEquals(20L, checks.times(key).attempt)
        now = 30
        checks.recordOutcome(key, uniffi.peerunlock_mobile.UnlockOutcome.OBSERVED_UNLOCKED.result)
        now = 40
        checks.record(key, ServerStatus.Unreachable)
        assertEquals(RowTime("Unlock outcome", 30), checks.rowTime(key, checks.visibleOutcome(key)!!))
        now = 50
        checks.record(key, ServerStatus.TimedOut)
        elapsed = 60_000
        checks.expireOutcomes()
        assertNull(checks.visibleOutcome(key))
        assertEquals(RowTime("Last status check", 50), checks.rowTime(key, checks[key]))
        assertNull(checks.rowTime(key, ServerStatus.Error("No active network")))
        now = 60
        checks.recordAttempt(key)
        now = 70
        checks.recordOutcome(key, uniffi.peerunlock_mobile.UnlockOutcome.UNKNOWN.result)
        assertEquals(ServerTimes(check = 50, attempt = 60, outcome = 70, success = 30), checks.times(key))
        checks.forgetOutcome(key)
        checks.restoreInterruptedSubmission(listOf(server(key)), listOf(key, server(key).pin))
        assertNull(checks.rowTime(key, ServerStatus.Unconfirmed))
        assertEquals(ServerTimes(), checks.times(key))
    }

    @Test fun cancelledAndSupersededChecksCannotAdvanceTime() = runBlocking {
        var now = 1L
        val checks = StatusChecks(this, now = { now })
        checks.start {}
        val gate = CompletableDeferred<Unit>()
        val late = checks.refresh("lab", unexpected) {
            withContext(NonCancellable) { gate.await() }
            ServerStatus.Awaiting
        }!!
        yield()
        checks.record("lab", ServerStatus.NotAwaiting)
        now = 2
        gate.complete(Unit)
        late.join()
        checks.refresh("lab", unexpected) { throw ClientException.Cancelled("test") }!!.join()
        assertEquals(RowTime("Last status check", 1), checks.rowTime("lab", checks["lab"]))
        checks.stop()
    }

    @Test fun relativeTimeUsesCompactUnits() {
        assertEquals("Just now", relativeTime(1000, 0))
        assertEquals("15s ago", relativeTime(1000, 16_000))
        assertEquals("2m ago", relativeTime(1000, 121_000))
        assertEquals("1h ago", relativeTime(1000, 3_601_000))
    }

    @Test fun timestampIsEligibleAtEitherSignedZeroAndAfterSwipeReset() {
        for (offset in listOf(0f, -0f, -0.1f, 0.1f)) {
            assertEquals(0, swipeRevealPixels(offset, 144f))
        }
        assertEquals(1, swipeRevealPixels(-1f, 144f))
        assertEquals(144, swipeRevealPixels(-150f, 144f))
    }

    @Test fun sectionsKeepStoreOrderAndOnlyNativeUnreachableGoesLast() {
        val entries = ('a'..'h').map { server(it.toString()) }
        val states = listOf(statusFailure(ClientException.Unreachable("test")), ServerStatus.Unchecked,
            RequestStatus.Awaiting(ByteArray(16)).rowStatus, RequestStatus.Unavailable.rowStatus,
            ServerStatus.Checking, RequestStatus.NotAwaiting.rowStatus, ServerStatus.Awaiting,
            statusFailure(ClientException.TimedOut("test")))
        val statuses = entries.zip(states).toMap().toMutableMap()
        fun groups() = groupServers(entries, statuses::getValue).values.map { rows -> rows.map { it.key } }
        assertEquals(listOf(listOf("c", "g"), listOf("d", "f"), listOf("b", "e", "h"), listOf("a")), groups())
        assertNotEquals(states[3].label, states[5].label)
        assertEquals(ServerStatus.BackendUnavailable, states[3])
        assertEquals("Unlock unavailable", states[3].label)
        for (status in listOf(states.first(), states.last())) {
            assertTrue(status is ServerStatus.UnreachableRow)
            assertEquals("Unreachable", status.label)
        }
        assertEquals("Server unreachable", states.first().detail)
        assertEquals("Connection timed out", states.last().detail)
        statuses[entries.first()] = ServerStatus.Awaiting
        assertEquals(listOf(listOf("a", "c", "g"), listOf("d", "f"), listOf("b", "e", "h")), groups())
    }

    @Test fun activeAndActionableRowsPrecedeRecentResults() {
        val states = listOf(ServerStatus.Unlocked, ServerStatus.Unconfirmed, ServerStatus.Awaiting,
            ServerStatus.Unlocking, ServerStatus.StillLocked, ServerStatus.NotAwaiting)
        val rows = states.indices.map { server(it.toString()) }
        val groups = groupServers(rows, { states[it.key.toInt()] }, { it == rows[1] })
        assertEquals(listOf(rows[3], rows[1], rows[2], rows[4], rows[0], rows[5]), groups.values.flatten())
        assertSame(ServerStatus.TimedOut, statusFailure(ClientException.TimedOut("test")))
        assertTrue(statusFailure(ClientException.IdentityVerification("test")) is ServerStatus.Error)
    }

    @Test fun slowAndSupersededResponsesDoNotBlockOtherRowsOrReplaceNewerStatus() = runBlocking {
        val checks = StatusChecks(this)
        checks.start {}
        val release = CompletableDeferred<Unit>()
        checks.refresh("slow", unexpected) {
            withContext(NonCancellable) { release.await() }
            ServerStatus.Unreachable
        }
        checks.refresh("fast", unexpected) { ServerStatus.Awaiting }
        yield()
        assertSame(ServerStatus.Checking, checks["slow"])
        assertSame(ServerStatus.Awaiting, checks["fast"])
        checks.stop()
        assertSame(ServerStatus.Unchecked, checks["slow"])
        checks.record("slow", ServerStatus.NotAwaiting) // A fresh transaction owns this result.
        assertNull(checks.refresh("slow", unexpected) { error("Poll during unlock") })
        checks.start {}
        val newReply = CompletableDeferred<Unit>()
        checks.refresh("slow", unexpected) { newReply.await(); ServerStatus.Awaiting }
        release.complete(Unit)
        yield()
        assertSame(ServerStatus.NotAwaiting, checks["slow"])
        newReply.complete(Unit)
        yield()
        assertSame(ServerStatus.Awaiting, checks["slow"])
        assertSame(ServerStatus.Awaiting, checks["fast"])
        checks.stop()
    }

    @Test fun onlyAnOwnedAutomaticPendingStatusSupersedesConfirmedUnlock() = runBlocking {
        val checks = StatusChecks(this)
        checks.start {}
        val stale = CompletableDeferred<Unit>()
        checks.refresh("lab", unexpected) {
            withContext(NonCancellable) { stale.await() }
            ServerStatus.Awaiting
        }
        yield()
        checks.stop()
        val result = uniffi.peerunlock_mobile.UnlockOutcome.OBSERVED_UNLOCKED.result
        checks.recordOutcome("lab", result)
        assertEquals(ServerStatus.Unlocked, checks.visibleOutcome("lab"))
        checks.start {}
        checks.refresh("lab", unexpected, explicit = false) { ServerStatus.Unreachable }!!.join()
        stale.complete(Unit)
        yield()
        assertEquals(ServerStatus.Unreachable, checks["lab"])
        assertEquals(result, checks.outcome("lab"))
        assertEquals(ServerStatus.Unlocked, checks.visibleOutcome("lab"))
        checks.refresh("lab", unexpected, explicit = false) { ServerStatus.Awaiting }!!.join()
        assertNull(checks.visibleOutcome("lab"))
        assertEquals(result, checks.outcome("lab"))
        assertEquals(ServerStatus.Awaiting, checks["lab"])
        checks.stop()
    }

    @Test fun automaticTimeoutShowsReachabilityAtTheOriginalMonotonicDeadline() = runBlocking {
        var elapsed = 9000L
        val checks = StatusChecks(this, elapsedMillis = { elapsed })
        val result = uniffi.peerunlock_mobile.UnlockOutcome.OBSERVED_UNLOCKED.result
        val row = server("lab")
        checks.recordOutcome(row.key, result)
        checks.start {}
        suspend fun complete(status: ServerStatus) {
            checks.refresh(row.key, unexpected, explicit = false) { status }!!.join()
        }
        complete(ServerStatus.Unreachable)
        complete(ServerStatus.BackendUnavailable)
        val stale = CompletableDeferred<Unit>()
        val superseded = checks.refresh(row.key, unexpected) {
            withContext(NonCancellable) { stale.await() }
            ServerStatus.Unreachable
        }!!
        yield()
        checks.stop()
        checks.start {}
        stale.complete(Unit)
        superseded.join()
        checks.refresh(row.key, unexpected) { throw ClientException.Cancelled("test") }!!.join()
        assertSame(ServerStatus.Unlocked, checks.visibleOutcome(row.key))

        checks.refresh(row.key, ::statusFailure, explicit = false) { throw ClientException.TimedOut("test") }!!.join()
        elapsed += 59_999
        assertSame(ServerStatus.Unlocked, checks.displayedStatus(row.key))
        elapsed++
        // A row read after resume is correct even before the next foreground clock tick.
        assertSame(ServerStatus.TimedOut, checks.displayedStatus(row.key))
        assertEquals("Unreachable", checks.displayedStatus(row.key).label)
        checks.expireOutcomes()
        complete(ServerStatus.NotAwaiting)
        assertNull(checks.visibleOutcome(row.key))
        assertEquals(result, checks.outcome(row.key))
        checks.stop()
    }

    @Test fun repeatedAutomaticNoPendingResponsesKeepTheOriginalSuccessDeadline() = runBlocking {
        var elapsed = 7_000L
        val checks = StatusChecks(this, elapsedMillis = { elapsed })
        val success = UnlockOutcome.OBSERVED_UNLOCKED.result
        checks.recordOutcome("lab", success)
        checks.start {}
        for (time in listOf(37_000L, 66_999L)) {
            elapsed = time
            checks.refresh("lab", unexpected, explicit = false) { RequestStatus.NotAwaiting.rowStatus }!!.join()
            assertSame(ServerStatus.NotAwaiting, checks["lab"])
            assertSame(ServerStatus.Unlocked, checks.displayedStatus("lab"))
        }
        elapsed = 67_000L
        checks.expireOutcomes()
        assertSame(ServerStatus.NotAwaiting, checks.displayedStatus("lab"))
        assertSame(success, checks.outcome("lab"))
        checks.stop()
    }

    @Test fun completedExplicitChecksSupersedeSuccessAndKeepHistory() = runBlocking {
        val checks = StatusChecks(this, elapsedMillis = { 0L })
        val result = UnlockOutcome.OBSERVED_UNLOCKED.result
        checks.start {}
        val row = server("lab")
        checks.recordOutcome(row.key, result)
        val complete = CompletableDeferred<Unit>()
        checks.refreshAll(listOf(row), false, unexpected) { awaitCancellation() }
        assertFalse(checks.rowProgress(row.key))
        val explicit = checks.refresh(row.key, ::statusFailure) {
            complete.await()
            throw ClientException.TimedOut("fixture")
        }!!
        assertTrue(checks.rowProgress(row.key))
        checks.refreshAll(listOf(row), true, unexpected) { error("Duplicate explicit read") }
        assertFalse(checks.rowProgress(row.key))
        assertSame(ServerStatus.Unlocked, checks.displayedStatus(row.key))
        complete.complete(Unit)
        explicit.join()
        assertSame(ServerStatus.TimedOut, checks.displayedStatus(row.key))
        assertEquals(result, checks.outcome(row.key))
        for (status in listOf(ServerStatus.NotAwaiting, ServerStatus.BackendUnavailable, ServerStatus.Awaiting)) {
            checks.recordOutcome("lab", result)
            checks.refresh("lab", unexpected) { status }!!.join()
            assertSame(status, checks.displayedStatus("lab"))
            assertEquals(result, checks.outcome("lab"))
        }
        checks.recordOutcome("lab", UnlockOutcome.DELIVERY_UNCONFIRMED.result)
        checks.refresh("lab", ::statusFailure) { throw ClientException.TimedOut("test") }!!.join()
        assertSame(ServerStatus.Unconfirmed, checks.displayedStatus("lab"))
        checks.stop()
    }

    @Test fun failedFreshFallbackCheckShowsTimeoutAndPreservesRemovalInDetails() = runBlocking {
        val row = server("lab")
        val checks = StatusChecks(this)
        checks.recordOutcome(row.key, UnlockOutcome.NEW_REQUEST.result)
        checks.credentialRemovedAfterRejection(row.key)
        val fresh = UnlockStep.Checking(row, fallback = ManualFallback.Removed)
        assertSame(ServerStatus.StillLocked, checks.displayedStatus(row.key))
        checks.recordCheckedStatus(fresh, statusFailure(ClientException.TimedOut("fixture")))
        assertSame(ServerStatus.TimedOut, checks.displayedStatus(row.key))
        assertEquals(UnlockOutcome.NEW_REQUEST, checks.outcome(row.key)?.native)
        assertTrue(checks.outcome(row.key)!!.detail.contains("Saved passphrase removed."))
    }

    @Test fun foregroundClockExpiresSuccessAfterSleepWithoutAnyStatusRead() = runBlocking {
        var elapsed = 0L
        val checks = StatusChecks(this, now = { 123L }, elapsedMillis = { elapsed })
        val result = uniffi.peerunlock_mobile.UnlockOutcome.OBSERVED_UNLOCKED.result
        checks.recordOutcome("lab", result)
        checks.stop()
        elapsed += 3_600_000
        checks.expireOutcomes()
        assertNull(checks.visibleOutcome("lab"))
        assertSame(ServerStatus.Unchecked, checks["lab"])
        assertEquals(result, checks.outcome("lab"))
        assertEquals(123L, checks.times("lab").success)
    }

    @Test fun clearedCheckCannotPublishOrReportAnObsoleteError() = runBlocking {
        val checks = StatusChecks(this)
        checks.start {}
        val release = CompletableDeferred<Unit>()
        checks.refresh("edited", unexpected) {
            withContext(NonCancellable) { release.await() }
            error("late")
        }
        yield()
        checks.stop()
        release.complete(Unit)
        yield()
        assertSame(ServerStatus.Unchecked, checks["edited"])
    }

    @Test fun foregroundChecksImmediatelyAndPeriodicallyUntilPaused() = runBlocking {
        val intervals = mutableListOf<CompletableDeferred<Unit>>()
        val checks = StatusChecks(this) {
            val interval = CompletableDeferred<Unit>()
            intervals.add(interval)
            interval.await()
        }
        var calls = 0
        val tick = { calls++; Unit }
        checks.start(tick)
        checks.start(tick)
        yield()
        assertEquals(1, calls)
        intervals.single().complete(Unit)
        yield()
        assertEquals(2, calls)
        checks.stop()
        yield()
        assertNull(checks.refresh("paused", unexpected) { error("Poll while paused") })
        val oldInterval = intervals.last()
        checks.start(tick)
        checks.start(tick)
        yield()
        assertEquals(3, calls)
        oldInterval.complete(Unit)
        yield()
        assertEquals(3, calls)
        intervals.last().complete(Unit)
        yield()
        assertEquals(4, calls)
        checks.stop()
    }

    @Test(timeout = 10000) fun presentationExpiresWhileReadsCanStillPublish() = runBlocking {
        var now = 10L
        var elapsed = 0L
        val checks = StatusChecks(this, now = { now }, elapsedMillis = { elapsed })
        checks.start {}
        val reply = CompletableDeferred<Unit>()
        val pulled = server("pull")
        val success = UnlockOutcome.OBSERVED_UNLOCKED.result
        checks.recordOutcome(pulled.key, success)
        checks.refreshAll(listOf(pulled), true, ::statusFailure) {
            reply.await()
            throw ClientException.TimedOut("fixture")
        }
        val late = checks.refresh("new", unexpected, explicit = false) {
            reply.await()
            ServerStatus.NotAwaiting
        }!!
        val row = checks.refresh("row", ::statusFailure) { reply.await(); throw ClientException.TimedOut("fixture") }!!
        assertTrue(checks.pullRefreshing)
        assertFalse(checks.rowProgress("row"))
        assertSame(ServerStatus.Checking, checks["new"])
        now += STATUS_PRESENTATION_MS + 100
        delay(STATUS_PRESENTATION_MS + 100)
        assertFalse(checks.pullRefreshing)
        assertFalse(checks.rowProgress("row"))
        assertFalse(checks.rowProgress("new"))
        assertNull(checks.times("new").check)
        assertSame(ServerStatus.Unchecked, checks["untouched"])
        assertSame(ServerStatus.Pending, checks["new"])
        val pending = checks.displayedStatus("row")
        assertTrue(pending is ServerStatus.UnreachableRow)
        assertEquals("Unreachable", pending.label)
        assertEquals("Status check pending", pending.detail)
        val pendingTime = checks.rowTime("row", pending)
        assertEquals(RowTime("Status check requested", 10L), pendingTime)
        assertEquals("5s ago", relativeTime(pendingTime!!.millis, now))
        assertNull(checks.times("row").check)
        elapsed = 59_999L
        assertSame(ServerStatus.Unlocked, checks.displayedStatus(pulled.key))
        elapsed = 60_000L
        assertSame(ServerStatus.Pending, checks.displayedStatus(pulled.key))
        checks.expireOutcomes()
        assertSame(ServerStatus.Pending, checks.displayedStatus(pulled.key))
        assertNull(checks.times(pulled.key).check)
        reply.complete(Unit)
        late.join()
        row.join()
        assertSame(ServerStatus.TimedOut, checks["row"])
        assertEquals(pending.label, checks["row"].label)
        assertEquals("Connection timed out", checks["row"].detail)
        assertEquals(RowTime("Last status check", now), checks.rowTime("row", checks.displayedStatus("row")))
        assertSame(ServerStatus.NotAwaiting, checks["new"])
        assertEquals(now, checks.times("new").check)
        assertSame(ServerStatus.TimedOut, checks.displayedStatus(pulled.key))
        assertEquals(success, checks.outcome(pulled.key))
        checks.stop()
    }

    @Test fun rowChecksStayIndependentAndDiscoveryRequiresAnotherTapToUnlock() = runBlocking {
        val checks = StatusChecks(this)
        checks.start {}
        checks.record("offline", ServerStatus.Unreachable)
        val reply = CompletableDeferred<ServerStatus>()
        val started = mutableSetOf<String>()
        var unlocks = 0
        fun tap(key: String, awaiting: Boolean) = checks.tap(key, awaiting, unexpected,
            read = { started.add(key); reply.await() }, unlock = { unlocks++ })
        tap("unchecked", false)
        tap("offline", true) // The rendered action can be older than the current status.
        yield()
        assertEquals(setOf("unchecked", "offline"), started)
        assertEquals(0, unlocks)
        reply.complete(ServerStatus.Awaiting)
        yield()
        assertSame(ServerStatus.Awaiting, checks["unchecked"])
        assertSame(ServerStatus.Awaiting, checks["offline"])
        assertEquals(0, unlocks)
        tap("offline", true)
        assertEquals(1, unlocks)
        checks.stop()
    }

    @Test(timeout = 12000) fun pullDeadlineIncludesQueuedRowsAndExplicitResultsPublishIndividually() = runBlocking {
        val checks = StatusChecks(this)
        val rows = (1..8).map { server(it.toString()) }
        val success = UnlockOutcome.OBSERVED_UNLOCKED.result
        rows.forEach { checks.recordOutcome(it.key, success) }
        val replies = rows.associateWith { CompletableDeferred<ServerStatus>() }
        val started = mutableListOf<SavedServer>()
        checks.start {}
        checks.refreshAll(rows, true, ::statusFailure) {
            started.add(it)
            replies.getValue(it).await()
        }
        yield()
        assertEquals(rows.take(4), started)
        replies.getValue(rows.first()).completeExceptionally(ClientException.TimedOut("test"))
        yield()
        assertSame(ServerStatus.TimedOut, checks.displayedStatus(rows.first().key))
        assertSame(success, checks.outcome(rows.first().key))
        assertTrue(checks.pullRefreshing)
        delay(STATUS_PRESENTATION_MS + 100)
        assertFalse(checks.pullRefreshing)
        assertFalse(rows.last() in started)
        assertSame(ServerStatus.Unlocked, checks.displayedStatus(rows.last().key))
        rows.drop(1).dropLast(1).forEach { replies.getValue(it).complete(ServerStatus.NotAwaiting) }
        while (rows.last() !in started) yield()
        assertFalse(checks.pullRefreshing)
        replies.getValue(rows.last()).complete(ServerStatus.Awaiting)
        yield()
        assertSame(ServerStatus.Awaiting, checks.displayedStatus(rows.last().key))
        assertSame(success, checks.outcome(rows.last().key))
        checks.stop()
    }

    @Test(timeout = 5000) fun unlockSettlementPreservesBothRefreshGesturesThroughRestartAndNativeCompletion() = runBlocking {
        for (pull in listOf(false, true)) {
            var clock = 0L
            val checks = StatusChecks(this, elapsedMillis = { clock })
            val rows = (1..6).map { server(it.toString()) }
            val row = rows.last()
            val success = UnlockOutcome.OBSERVED_UNLOCKED.result
            val release = CompletableDeferred<Unit>()
            val reads = mutableListOf<String>()
            val slotsFilled = CompletableDeferred<Unit>()
            checks.recordOutcome(row.key, success)
            checks.recordOutcome(rows.first().key, success)
            if (pull) checks.refreshAll(rows, true, unexpected) { error("Polling is retired") }
            else checks.tap(row.key, false, unexpected, { error("Polling is retired") }, { error("Unexpected unlock") })
            assertSame(ServerStatus.Unlocked, checks.displayedStatus(row.key))

            // PeerModel resumes with an automatic tick after local outcome handling finishes.
            clock += STATUS_PRESENTATION_MS + 1
            checks.start {
                checks.refreshAll(rows, false, ::statusFailure) {
                    reads.add(it.key)
                    if (reads.size == 4) slotsFilled.complete(Unit)
                    release.await()
                    throw ClientException.TimedOut("fixture")
                }
            }
            slotsFilled.await()
            assertFalse(checks.pullRefreshing)
            assertEquals(4, reads.size)
            // Join the queued explicit owner. A later retirement must retain its user intent.
            if (pull) checks.tap(row.key, false, unexpected, { error("Duplicated queued check") }, { error("Unexpected unlock") })
            checks.stop(keepExplicit = true)
            val last = CompletableDeferred<Unit>()
            reads.clear()
            checks.start {
                checks.refreshAll(rows, false, ::statusFailure) {
                    reads.add(it.key)
                    if (it == row) last.await()
                    throw ClientException.TimedOut("fixture")
                }
            }
            while (row.key !in reads) yield()
            assertSame(if (pull) ServerStatus.TimedOut else ServerStatus.Unlocked, checks.displayedStatus(rows.first().key))
            assertSame(ServerStatus.Unlocked, checks.displayedStatus(row.key))
            last.complete(Unit)
            yield()
            assertSame(ServerStatus.TimedOut, checks.displayedStatus(row.key))
            assertSame(success, checks.outcome(row.key))
            assertEquals(rows.size, reads.size)
            checks.stop()
        }
    }

    @Test fun rowTapSupersedesOnlyItsAutomaticRead() = runBlocking {
        var now = 1L
        val checks = StatusChecks(this, now = { now })
        checks.start {}
        val release = CompletableDeferred<Unit>()
        val retired = checks.refresh("lab", unexpected, explicit = false) {
            withContext(NonCancellable) { release.await() }
            error("Late error")
        }!!
        val sibling = checks.refresh("peer", unexpected, explicit = false) {
            release.await()
            ServerStatus.NotAwaiting
        }!!
        yield()
        checks.refresh("lab", unexpected) { ServerStatus.Awaiting }!!.join()
        assertTrue(retired.isCancelled)
        now++
        release.complete(Unit)
        retired.join()
        sibling.join()
        assertSame(ServerStatus.Awaiting, checks["lab"])
        assertEquals(1L, checks.times("lab").check)
        assertSame(ServerStatus.NotAwaiting, checks["peer"])
        checks.stop()
    }

    @Test fun explicitAgeStartsInsidePermitAndJoinsDoNotRenewIt() = runBlocking {
        var clock = 0L
        val checks = StatusChecks(this, elapsedMillis = { clock })
        checks.start {}
        val slots = (1..4).map { checks.refresh("busy$it", unexpected) { awaitCancellation() }!! }
        val late = CompletableDeferred<Unit>()
        val queued = checks.refresh("lab", unexpected) {
            withContext(NonCancellable) { late.await() }
            ServerStatus.Unreachable
        }!!
        yield()
        clock = 30_000
        fun duplicate(explicit: Boolean = true) =
            checks.refresh("lab", unexpected, explicit) { error("Duplicate") }
        assertSame(queued, duplicate())
        slots.first().cancel()
        slots.first().join()
        yield()
        clock += EXPLICIT_COALESCING_MS - 1
        assertSame(queued, duplicate())
        clock++
        assertSame(queued, duplicate(explicit = false))
        val replacement = checks.refresh("lab", unexpected) { ServerStatus.Awaiting }!!
        assertTrue(queued.isCancelled)
        slots.last().cancel()
        replacement.join()
        late.complete(Unit)
        queued.join()
        assertSame(ServerStatus.Awaiting, checks["lab"])
        checks.stop()
    }

    @Test(timeout = 5000) fun pullReplacesAutomaticBatchAndCoalescesQueuedExplicitRows() = runBlocking {
        val checks = StatusChecks(this, elapsedMillis = { 0L })
        val entries = (1..10).map { server(it.toString()) }
        val reply = CompletableDeferred<Unit>()
        var active = 0
        var peak = 0
        val automatic = mutableListOf<SavedServer>()
        val explicit = mutableListOf<SavedServer>()
        suspend fun read(row: SavedServer, calls: MutableList<SavedServer>): ServerStatus {
            calls.add(row)
            peak = maxOf(peak, ++active)
            try {
                reply.await()
                return ServerStatus.NotAwaiting
            } finally {
                active--
            }
        }
        checks.start {}
        checks.record(entries.first().key, ServerStatus.Awaiting)
        checks.refreshAll(entries, false, unexpected) { read(it, automatic) }
        yield()
        assertSame(ServerStatus.Awaiting, checks[entries.first().key])
        assertFalse(checks.rowProgress(entries.first().key))
        assertTrue(checks.rowProgress(entries[1].key))
        assertEquals(entries.take(4), automatic)
        checks.refreshAll(entries, true, unexpected) { read(it, explicit) }
        checks.refreshAll(entries, true, unexpected) { error("Duplicate pull") }
        checks.refreshAll(entries, false, unexpected) { error("Overlapping tick") }
        checks.refresh(entries.last().key, unexpected) { error("Duplicate row check") }
        assertTrue(checks.pullRefreshing)
        assertFalse(checks.rowProgress(entries[1].key))
        reply.complete(Unit)
        while (checks.pullRefreshing) yield()
        assertEquals(entries, explicit)
        assertEquals(entries.take(4), automatic)
        assertEquals(4, peak)
        assertEquals(0, active)
        checks.stop()
    }
}
