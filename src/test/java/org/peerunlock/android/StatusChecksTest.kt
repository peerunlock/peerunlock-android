package org.peerunlock.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.UnlockOutcome

class StatusChecksTest {
    private class Clock {
        var time = 0L
        private val timers = mutableMapOf<CompletableDeferred<Unit>, Long>()

        suspend fun sleep(ms: Long) {
            if (ms == 0L) return
            val timer = CompletableDeferred<Unit>()
            timers[timer] = time + ms
            try { timer.await() } finally { timers.remove(timer) }
        }

        fun advance(to: Long) {
            require(to >= time)
            while (true) {
                val next = timers.values.minOrNull()?.takeIf { it <= to } ?: break
                time = next
                timers.filterValues { it == next }.keys.forEach { it.complete(Unit) }
            }
            time = to
        }
    }

    private class Call(val server: SavedServer, val start: Long) {
        val key get() = server.key
        val reply = CompletableDeferred<ServerStatus>()
        fun finish(status: ServerStatus = ServerStatus.NotAwaiting) { reply.complete(status) }
    }

    private class Fixture(ignoreCancellation: Boolean = false,
                          failure: (Exception) -> ServerStatus = { throw AssertionError("Obsolete failure", it) }) : AutoCloseable {
        val clock = Clock()
        val calls = mutableListOf<Call>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val checks = StatusChecks(scope, read = {
            beginStatus()
            val call = Call(it, clock.time)
            calls.add(call)
            if (ignoreCancellation) withContext(NonCancellable) { call.reply.await() } else call.reply.await()
        }, failure = failure, elapsed = { clock.time },
            now = { clock.time + 10_000 }, sleep = clock::sleep)

        fun enroll(vararg keys: String, suspended: String? = null, active: Boolean = true) =
            checks.reconcile(keys.map { SavedServer(it, it, "ab".repeat(32), null) }, active, suspended)
        fun row(key: String) = checks[key]!!
        fun starts(key: String) = calls.filter { it.key == key }.map { it.start }
        override fun close() {
            checks.stop()
            calls.forEach { it.finish() }
            scope.cancel()
        }
    }

    @Test fun schedulesStartToStartAndNeverAccumulateOverdueChecks() = Fixture().use { f ->
        f.enroll("fast", "slow", "overdue")
        f.calls[0].finish()
        f.clock.advance(25_000)
        f.calls[1].finish()
        f.clock.advance(30_000)
        assertEquals(listOf(0L, 30_000L), f.starts("fast"))
        assertEquals(listOf(0L, 30_000L), f.starts("slow"))
        f.calls[3].finish()
        f.clock.advance(95_000)
        assertEquals(listOf(0L), f.starts("overdue"))
        assertEquals(listOf(0L, 30_000L, 60_000L), f.starts("fast"))
        f.calls[2].finish()
        assertEquals(listOf(0L, 95_000L), f.starts("overdue"))
        f.calls.last().finish()
        f.clock.advance(124_999)
        assertEquals(2, f.starts("overdue").size)
    }

    @Test fun individualReplacementResetsOnlyOneScheduleAndDebouncesFromAcceptance() = Fixture().use { f ->
        f.enroll("a", "b")
        f.calls[1].finish()
        f.clock.advance(500)
        f.checks.refresh("a")
        assertNotNull(f.row("a").progress)
        f.calls.last().finish()
        assertNull(f.row("a").progress)
        f.checks.refresh("a") // The completed request imposes no cooldown, even in the same tick.
        val current = f.row("a").progress!!
        f.clock.advance(2499)
        f.checks.refresh("a")
        f.checks.refresh("a")
        assertSame(current, f.row("a").progress)
        assertEquals(2, current.shakes)
        assertEquals(500L, current.manualAt)
        assertEquals(1999f / 25_000, current.fraction(), 0f)
        f.clock.advance(2500)
        f.checks.refresh("a")
        assertNotSame(current, f.row("a").progress)
        assertEquals(0f, f.row("a").progress!!.fraction(), 0f)
        f.calls.last().finish()
        f.clock.advance(30_000)
        assertEquals(listOf(0L, 30_000L), f.starts("b"))
        assertEquals(listOf(0L, 500L, 500L, 2500L), f.starts("a"))
        f.clock.advance(32_500)
        assertEquals(32_500L, f.starts("a").last())
        assertNull(f.row("a").progress!!.manualAt)
    }

    @Test fun globalReplacesIndividualAndDebouncesOnlySubsequentGlobalGestures() = Fixture().use { f ->
        f.enroll("a", "b")
        f.checks.refresh("a")
        f.clock.advance(100)
        f.checks.refreshAll()
        assertEquals(listOf(0L, 0L, 100L), f.starts("a"))
        assertNotNull(f.row("a").progress)
        assertNotNull(f.row("b").progress)
        f.calls.last().finish()
        assertNull(f.row("b").progress)
        f.clock.advance(2099)
        f.checks.refreshAll()
        f.clock.advance(2100)
        f.checks.refreshAll()
        assertEquals(listOf(0L, 100L, 2100L), f.starts("b"))
        assertEquals(2100L, f.starts("a").last())
    }

    @Test fun queuedProgressWaitsForAdmissionAndLateCompletionStillPublishes() = Fixture(true).use { f ->
        f.enroll("a", "b", "c", "d", "queued")
        assertEquals(4, f.calls.size)
        val automatic = f.row("queued").progress!!
        assertNull(automatic.started)
        f.checks.refresh("queued")
        val manual = f.row("queued").progress!!
        assertNotSame(automatic, manual)
        f.clock.advance(5000)
        assertNull(manual.started)
        assertEquals(0f, manual.fraction(), 0f)
        assertTrue(f.starts("queued").isEmpty())
        f.calls[0].finish()
        assertEquals(listOf(5000L), f.starts("queued"))
        assertEquals(5000L, manual.started)
        f.clock.advance(8000)
        assertEquals(0.12f, manual.fraction(), 0f)
        f.calls.last().finish(ServerStatus.Awaiting)
        assertEquals(CheckedStatus(ServerStatus.Awaiting, 18_000), f.row("queued").latest)
        f.clock.advance(30_000)
        f.calls.last().finish() // Release a permit before the queued server is due.
        f.clock.advance(35_000)
        assertEquals(listOf(5000L, 35_000L), f.starts("queued"))
    }

    @Test fun replacedOwnersCannotChangePublicationProgressOrDeadline() = Fixture(true).use { f ->
        f.enroll("lab")
        f.checks.refresh("lab")
        assertEquals(1, f.calls.size) // The retired native read still owns its permit.
        f.calls[0].finish(ServerStatus.Awaiting)
        assertEquals(2, f.calls.size)
        f.clock.advance(2000)
        f.checks.refresh("lab")
        f.calls[1].reply.completeExceptionally(ClientException.Unauthorized("obsolete"))
        assertNull(f.row("lab").latest)
        f.clock.advance(7000)
        assertEquals(0.2f, f.row("lab").progress!!.fraction(), 0f)
        f.calls.last().finish(ServerStatus.Unreachable)
        assertNull(f.row("lab").progress)
        assertEquals(CheckedStatus(ServerStatus.Unreachable, 17_000), f.row("lab").latest)
        f.clock.advance(32_000)
        assertEquals(listOf(0L, 0L, 2000L, 32_000L), f.starts("lab"))
        assertSame(ServerStatus.Unreachable, f.row("lab").latest!!.status)
    }

    @Test fun oneRetiringServerCannotConsumeTheOtherNativePermits() = Fixture(true).use { f ->
        f.enroll("slow", "healthy")
        f.calls[1].finish()
        for (at in 1L..5) {
            f.clock.advance(at * 2000)
            f.checks.refresh("slow")
        }
        f.clock.advance(30_000)
        assertEquals(listOf(0L), f.starts("slow"))
        assertEquals(listOf(0L, 30_000L), f.starts("healthy"))
        assertNull(f.row("slow").progress!!.started)
        f.calls[0].finish(ServerStatus.Unreachable)
        assertNull(f.row("slow").latest)
        assertEquals(listOf(0L, 30_000L), f.starts("slow"))
        f.calls.last().finish(ServerStatus.Awaiting)
        assertSame(ServerStatus.Awaiting, f.row("slow").latest?.status)
    }

    @Test fun visibleAwaitingAdmitsImmediatelyAndObsoleteOrRefreshIntentCannotUnlock() = Fixture().use { f ->
        f.enroll("a")
        val row = f.row("a")
        f.calls.single().finish(ServerStatus.Awaiting)
        f.clock.advance(1000) // The row is first presented well after the native reply.
        val intent = AwaitingPresentation(row.awaitingPeriod!!)
        var unlocks = 0
        fun tap(action: AwaitingPresentation?) = f.checks.tap(row.server, action) { unlocks++ }
        tap(intent)
        assertEquals(1, unlocks)
        tap(null)
        f.calls.last().finish(ServerStatus.Awaiting)
        tap(intent)
        assertEquals(2, unlocks)
        tap(null)
        assertEquals(2, unlocks)
        row.publish(ServerStatus.NotAwaiting, 99)
        tap(intent)
        row.publish(ServerStatus.Awaiting, 100)
        tap(intent)
        val scrolledAway = AwaitingPresentation(row.awaitingPeriod!!).apply { visible = false }
        tap(scrolledAway)
        assertEquals(2, unlocks)
    }

    @Test fun statusAndOutcomeRemainIndependentAfterUnconfirmedDelivery() = Fixture().use { f ->
        val history = UnlockHistory(UnlockResult.Reported(UnlockOutcome.DELIVERY_UNCONFIRMED), 123)
        f.enroll("a")
        val check = f.row("a")
        fun snapshot() = ServerRowState(check.server, check, history)
        assertSame(ServerStatus.Unknown, snapshot().status)
        f.calls.single().finish(ServerStatus.Awaiting)
        f.checks.refresh("a")
        val refreshing = snapshot()
        assertSame(ServerStatus.Awaiting, refreshing.status)
        assertEquals(10_000L, refreshing.checkedAt)
        assertNotNull(refreshing.awaitingPeriod)
        assertNotNull(refreshing.progress)
        f.clock.advance(2300)
        f.calls.last().finish()
        val completed = snapshot()
        assertSame(ServerStatus.NotAwaiting, completed.status)
        assertEquals(12_300L, completed.checkedAt)
        assertNull(completed.awaitingPeriod)
        assertNull(completed.progress)
        assertSame(refreshing.history, completed.history)
        assertEquals("Unconfirmed", completed.history!!.result.label)
        assertEquals(123L, completed.history.at)
    }

    @Test fun removingOrAddingEnrollmentDoesNotRestartPeersOrPublishRetiredReads() = Fixture(true).use { f ->
        f.enroll("a", "b")
        f.calls[1].finish()
        f.clock.advance(500)
        f.enroll("b", "c")
        f.enroll("a", "b", "c")
        f.calls.first().finish(ServerStatus.Awaiting)
        assertNull(f.row("a").latest)
        f.clock.advance(30_000)
        assertEquals(listOf(0L, 30_000L), f.starts("b"))
        assertEquals(listOf(500L), f.starts("c"))
    }

    @Test fun repeatedEditsWaitForRetiredNativeReadOutsideTheSharedPermits() = Fixture(true).use { f ->
        f.enroll("edited", "busy1", "busy2", "healthy")
        val retired = f.row("edited")
        val siblings = f.calls.drop(1).map { it.server }
        f.calls.last().finish()
        val renamed = retired.server.copy(name = "Renamed")
        val redirected = renamed.copy(direct = "127.0.0.1:1234")
        for (edit in listOf(renamed, redirected)) {
            f.checks.forget(edit.key)
            f.checks.reconcile(siblings + edit, true, null)
            assertEquals(listOf(0L), f.starts(edit.key))
        }
        f.clock.advance(30_000)
        assertEquals(listOf(0L, 30_000L), f.starts("healthy"))
        f.calls.first().finish(ServerStatus.Awaiting)
        assertEquals(listOf(0L, 30_000L), f.starts("edited"))
        assertEquals(redirected, f.calls.last().server)
        assertNull(retired.latest)
        val current = f.row("edited")
        assertNull(current.latest)
        assertNull(current.awaitingPeriod)
        f.calls.last().finish()
        assertEquals(CheckedStatus(ServerStatus.NotAwaiting, 40_000), current.latest)
    }

    @Test fun networkLossClearsBothTimesAndEligibility() = Fixture().use { f ->
        f.enroll("a")
        f.calls.single().finish(ServerStatus.Awaiting)
        val check = f.row("a")
        assertEquals(10_000L, ServerRowState(check.server, check, null).observedSince)
        f.clock.advance(10_000)
        f.enroll("a", active = false)
        val row = ServerRowState(check.server, check, null, ServerStatus.Error("No active network"))
        assertEquals("No active network", row.status.detail)
        assertNull(row.observedSince)
        assertNull(row.checkedAt)
        assertNull(row.awaitingPeriod)
    }

    @Test fun foregroundAndNetworkReturnRequireFreshAwaitingAndNewPresentation() = Fixture().use { f ->
        f.enroll("a")
        val check = f.row("a")
        f.calls.single().finish(ServerStatus.Awaiting)
        for (background in listOf(true, false)) {
            val old = AwaitingPresentation(check.awaitingPeriod!!)
            if (background) f.enroll("a", active = false) else f.checks.stop()
            f.enroll("a")
            f.clock.advance(f.clock.time + 10_000)
            assertNull(check.latest)
            assertNull(check.awaitingPeriod)
            f.checks.tap(check.server, old) { fail("Retained status granted unlock") }
            f.calls.last().finish(ServerStatus.Awaiting)
            val presented = AwaitingPresentation(check.awaitingPeriod!!)
            f.checks.tap(check.server, old) { fail("Retired presentation granted unlock") }
            var admitted = false
            f.checks.tap(check.server, presented) { admitted = true }
            assertTrue(admitted)
        }
    }

    @Test fun authenticatedStatusFailuresRevokeAwaitingAndPreserveHistory() = Fixture(failure = ::statusFailure).use { f ->
        f.enroll("a")
        val check = f.row("a")
        val history = UnlockHistory(UnlockResult.Unconfirmed, 123)
        for ((error, detail) in listOf(
            ClientException.Unauthorized("private") to "Client authorization failed",
            ClientException.IdentityVerification("private") to "Server identity verification failed",
            ClientException.KeyExchange("private") to "Required key exchange verification failed",
            ClientException.InvalidResponse("private") to "Invalid server response",
        )) {
            f.calls.last().finish(ServerStatus.Awaiting)
            val previous = AwaitingPresentation(check.awaitingPeriod!!)
            f.clock.advance(f.clock.time + 2000)
            f.checks.refresh("a")
            f.calls.last().reply.completeExceptionally(error)
            val row = ServerRowState(check.server, check, history)
            assertTrue(row.status is ServerStatus.Error)
            assertEquals(detail, row.status.detail)
            assertNull(row.awaitingPeriod)
            assertSame(history, row.history)
            f.checks.tap(check.server, previous) { fail("Security failure admitted unlock") }
            f.clock.advance(f.clock.time + 30_000)
        }
    }

    @Test fun retirementAndResumeCoalesceAndDiscardOldNetworkResults() = Fixture(true).use { f ->
        f.enroll("a")
        f.enroll("a", active = false)
        f.checks.refresh("a")
        f.checks.refreshAll()
        f.clock.advance(40_000)
        f.enroll("a")
        f.enroll("a")
        f.calls.first().finish(ServerStatus.Unreachable)
        assertNull(f.row("a").latest)
        assertNull(f.row("a").progress!!.manualAt)
        f.checks.stop() // Network configuration changed while foreground.
        f.enroll("a")
        f.calls[1].finish(ServerStatus.Awaiting) // Returns after the replacement was accepted.
        f.calls.last().finish()
        assertSame(ServerStatus.NotAwaiting, f.row("a").latest!!.status)
        assertEquals(listOf(0L, 40_000L, 40_000L), f.starts("a"))
    }

    @Test fun onlyTargetPausesThroughFreshCheckAuthorizationSubmissionAndSettlement() = Fixture(true).use { f ->
        f.enroll("target", "peer")
        val flow = UnlockFlow()
        val check = flow.begin(f.row("target").server)!!
        f.enroll("target", "peer", suspended = "target")
        f.calls[0].finish(ServerStatus.Unreachable)
        f.calls[1].finish()
        flow.checked(check, uniffi.peerunlock_mobile.RequestStatus.Awaiting(ByteArray(16)))
        f.clock.advance(30_000)
        f.calls.last().finish()
        val sending = flow.take(flow.step as UnlockStep.Prompt)!!
        f.clock.advance(60_000)
        f.calls.last().finish()
        flow.interrupt()
        f.clock.advance(90_000)
        assertSame(sending, flow.step)
        assertEquals(listOf(0L, 30_000L, 60_000L, 90_000L), f.starts("peer"))
        assertEquals(listOf(0L), f.starts("target"))
        flow.finish(sending)
        f.enroll("target", "peer")
        assertEquals(90_000L, f.starts("target").last())
        assertNull(f.row("target").progress!!.manualAt)
    }

    @Test fun automaticAndManualBudgetStaysVisibleThroughOverrunUntilSettlementOrCancellation() = Fixture().use { f ->
        f.enroll("lab")
        val row = f.row("lab")
        val auto = row.progress!!
        assertNull(auto.manualAt)
        assertEquals(0f, auto.fraction(), 0f)
        f.clock.advance(12_500)
        assertEquals(0.5f, auto.fraction(), 0f)
        f.checks.refresh("lab")
        val manual = row.progress!!
        assertEquals(0f, manual.fraction(), 0f)
        f.clock.advance(50_000)
        assertSame(manual, row.progress)
        assertEquals(1f, manual.fraction(), 0f)
        f.calls.last().finish()
        assertNotSame(manual, row.progress) // Already due, start a single new automatic read.
        assertEquals(0f, row.progress!!.fraction(), 0f)
        f.checks.stop()
        assertNull(row.progress)
        assertNull(row.latest)
    }

    @Test fun observationsSurviveConfirmationsAndDiagnosticsButNotTransitionsOrRetirement() = Fixture().use { f ->
        f.enroll("lab")
        val row = f.row("lab")
        val history = UnlockHistory(UnlockResult.Unconfirmed, 123)
        fun snapshot() = ServerRowState(row.server, row, history)
        f.calls.single().finish(ServerStatus.Unreachable)
        f.clock.advance(30_000)
        assertEquals(10_000L, snapshot().observedSince)
        f.calls.last().finish(ServerStatus.TimedOut)
        assertEquals(40_000L, snapshot().checkedAt)
        assertEquals(10_000L, snapshot().observedSince)
        f.checks.refresh("lab")
        f.clock.advance(31_000)
        f.calls.last().finish(ServerStatus.Error("first"))
        f.checks.refresh("lab")
        f.clock.advance(32_000)
        f.calls.last().finish(ServerStatus.Error("updated"))
        assertEquals("updated", snapshot().status.detail)
        assertEquals(41_000L, snapshot().observedSince)
        assertEquals(42_000L, snapshot().checkedAt)
        f.checks.stop()
        f.enroll("lab")
        assertSame(ServerStatus.Unknown, snapshot().status)
        assertNull(snapshot().observedSince)
        assertNull(snapshot().checkedAt)
        assertSame(history, snapshot().history)
    }

    @Test fun compactTimeAndUnreachableDiagnostics() {
        assertEquals("Just now", relativeTime(1000, 0))
        assertEquals("15s ago", relativeTime(1000, 16_000))
        assertEquals("2m ago", relativeTime(1000, 121_000))
        assertEquals("23d ago", relativeTime(0, 23 * 86_400_000L))
        assertEquals("Connection timed out", statusFailure(ClientException.TimedOut("fixture")).detail)
        assertEquals(ServerSection.Unreachable, statusFailure(ClientException.Unreachable("fixture")).section)
        assertEquals(0, swipeRevealPixels(-0.1f, 144f))
        assertEquals(144, swipeRevealPixels(-150f, 144f))
    }

    @Test fun daemonDisappearsAfterSuccessThenForegroundAndManualChecksPublish() =
        Fixture(ignoreCancellation = true, failure = ::statusFailure).use { f ->
            f.enroll("lab")
            val row = f.row("lab")
            f.calls.single().finish(ServerStatus.Awaiting)
            val flow = UnlockFlow()
            val check = flow.begin(row.server)!!
            f.enroll("lab", suspended = "lab")
            flow.checked(check, uniffi.peerunlock_mobile.RequestStatus.Awaiting(ByteArray(16)))
            val sending = flow.take(flow.step as UnlockStep.Prompt)!!
            f.clock.advance(1000)
            val success = UnlockHistory(UnlockResult.Reported(UnlockOutcome.OBSERVED_UNLOCKED), 11_000)
            assertTrue(flow.finish(sending))
            f.enroll("lab")
            assertSame(ServerStatus.Awaiting, row.latest?.status)
            f.calls.last().finish(ServerStatus.NotAwaiting)
            assertEquals(CheckedStatus(ServerStatus.NotAwaiting, 11_000), row.latest)

            for (due in listOf(31_000L, 61_000L, 91_000L)) {
                f.clock.advance(due)
                assertEquals(due, f.starts("lab").last())
                f.clock.advance(due + 8000)
                f.calls.last().reply.completeExceptionally(ClientException.TimedOut("offline"))
                assertEquals(CheckedStatus(ServerStatus.TimedOut, due + 18_000, 49_000), row.latest)
            }
            f.enroll("lab", active = false)
            f.clock.advance(121_000)
            f.enroll("lab")
            val retired = f.calls.last()
            f.clock.advance(122_000)
            f.checks.refresh("lab")
            assertNotNull(row.progress)
            f.clock.advance(130_000)
            assertNull(row.progress!!.started)
            retired.finish(ServerStatus.Awaiting)
            assertNull(row.latest)
            assertEquals(130_000L, f.calls.last().start)
            f.calls.last().reply.completeExceptionally(ClientException.Unreachable("offline"))
            val snapshot = ServerRowState(row.server, row, success)
            assertSame(ServerStatus.Unreachable, snapshot.status)
            assertEquals(140_000L, snapshot.checkedAt)
            assertEquals(11_000L, snapshot.history!!.at)
        }

    @Test fun greenIconUsesOnlyEligibleLiveStatesAndTheTimeOfVerifiedSuccess() {
        val server = SavedServer("lab", "Lab", "ab".repeat(32), null)
        val check = ServerCheck(server)
        val at = 100_000L
        val success = UnlockHistory(UnlockResult.Reported(UnlockOutcome.OBSERVED_UNLOCKED), at)
        for (status in listOf(ServerStatus.Unknown, ServerStatus.Unreachable, ServerStatus.TimedOut, ServerStatus.NotAwaiting)) {
            check.publish(status, at + 59_000)
            val row = ServerRowState(server, check, success)
            assertTrue(row.showRecentSuccess(at))
            assertTrue(row.showRecentSuccess(at + 59_999))
            assertFalse(row.showRecentSuccess(at + 60_000))
            assertSame(status, row.status)
            assertEquals(at + 59_000, row.checkedAt)
        }
        for (status in listOf(ServerStatus.Awaiting, ServerStatus.BackendUnavailable,
            statusFailure(ClientException.Unauthorized("test")), statusFailure(ClientException.IdentityVerification("test")),
            statusFailure(ClientException.KeyExchange("test")), statusFailure(ClientException.InvalidResponse("test")))) {
            check.publish(status, at)
            assertFalse(ServerRowState(server, check, success).showRecentSuccess(at))
        }
        assertFalse(ServerRowState(server, null, success, ServerStatus.Error("No active network")).showRecentSuccess(at))
        for (outcome in UnlockOutcome.entries.filter { it != UnlockOutcome.OBSERVED_UNLOCKED }) {
            assertFalse(ServerRowState(server, null, success.copy(result = UnlockResult.Reported(outcome))).showRecentSuccess(at))
        }
        for (invalid in listOf(Long.MIN_VALUE, -1L, 0L, at + 1, Long.MAX_VALUE)) {
            assertFalse(ServerRowState(server, null, success.copy(at = invalid)).showRecentSuccess(at))
        }
        assertFalse(ServerRowState(server, null, null).showRecentSuccess(at))
        assertFalse(ServerRowState(server, null, success.copy(result = UnlockResult.Unconfirmed)).showRecentSuccess(at))
    }

    @Test fun nativeCancellationFromACurrentEndpointPublishesAndKeepsChecking() =
        assertFailedReadContinues(ClientException.Cancelled("native"))

    @Test fun cancellationOfAnAwaitedDependencyDoesNotKillTheCurrentChecker() =
        assertFailedReadContinues(CancellationException("opening cancelled"))

    private fun assertFailedReadContinues(error: Exception) =
        Fixture(failure = ::statusFailure).use { f ->
            f.enroll("lab")
            val row = f.row("lab")
            f.calls.single().finish(ServerStatus.NotAwaiting)
            f.clock.advance(30_000)
            f.calls.last().reply.completeExceptionally(error)
            assertNotNull(row.owner)
            assertTrue(row.latest?.status is ServerStatus.Error)
            assertEquals("Status check cancelled", row.latest?.status?.detail)
            assertEquals(40_000L, row.latest?.at)
            f.clock.advance(60_000)
            f.calls.last().finish(ServerStatus.Awaiting)
            assertEquals(CheckedStatus(ServerStatus.Awaiting, 70_000), row.latest)
        }

    @Test fun replacementNeedsOnlyTheRetiredReadToSettle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val retiredRead = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<ServerStatus>()
        var reads = 0
        val checks = StatusChecks(scope, read = {
            when (++reads) {
                1 -> ServerStatus.NotAwaiting
                2 -> withContext(NonCancellable) { retiredRead.await(); ServerStatus.Awaiting }
                else -> reply.await()
            }
        }, failure = ::statusFailure, elapsed = { 0L })
        try {
            val server = SavedServer("lab", "Lab", "ab".repeat(32), null)
            checks.reconcile(listOf(server), true, null)
            checks.refresh("lab")
            checks.refreshAll()
            assertEquals(2, reads)
            retiredRead.complete(Unit)
            assertEquals(3, reads)
            assertSame(ServerStatus.NotAwaiting, checks["lab"]?.latest?.status)
            reply.complete(ServerStatus.Unreachable)
            assertSame(ServerStatus.Unreachable, checks["lab"]?.latest?.status)
        } finally {
            checks.stop()
            scope.cancel()
        }
    }
}
