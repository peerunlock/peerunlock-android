package org.peerunlock.android

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus

internal const val STATUS_PRESENTATION_MS = 5_000L
internal const val EXPLICIT_COALESCING_MS = 2_000L

internal enum class ServerSection { Active, Awaiting, Outcome, Reachable, Unknown, Unreachable }

internal sealed class ServerStatus(val section: ServerSection, val label: String, val detail: String = label) {
    data object Unlocking : ServerStatus(ServerSection.Active, "Unlocking…")
    data object Unlocked : ServerStatus(ServerSection.Outcome, "Unlocked")
    data object StillLocked : ServerStatus(ServerSection.Awaiting, "Still locked")
    data object Unconfirmed : ServerStatus(ServerSection.Outcome, "Unlock unconfirmed")
    data object RequestChanged : ServerStatus(ServerSection.Outcome, "Unlock request changed")
    data object Busy : ServerStatus(ServerSection.Outcome, "Another attempt in progress")
    data object UnlockUnavailable : ServerStatus(ServerSection.Outcome, "Unlock unavailable")
    data object NoRequest : ServerStatus(ServerSection.Outcome, "No pending unlock")
    data object NotSubmitted : ServerStatus(ServerSection.Outcome, "Passphrase not submitted")
    data object Awaiting : ServerStatus(ServerSection.Awaiting, "Awaiting unlock")
    data object NotAwaiting : ServerStatus(ServerSection.Reachable, "No pending unlock")
    data object BackendUnavailable : ServerStatus(ServerSection.Reachable, "Unlock unavailable")
    data object Unchecked : ServerStatus(ServerSection.Unknown, "Unchecked")
    data object Checking : ServerStatus(ServerSection.Unknown, "Checking…")
    sealed class UnreachableRow(section: ServerSection, detail: String) : ServerStatus(section, "Unreachable", detail)
    data object Pending : UnreachableRow(ServerSection.Unknown, "Status check pending")
    data object Unreachable : UnreachableRow(ServerSection.Unreachable, "Server unreachable")
    data object TimedOut : UnreachableRow(ServerSection.Unknown, "Connection timed out")
    class Error(message: String) : ServerStatus(ServerSection.Unknown, "Status unavailable", message)
}

internal val RequestStatus.rowStatus get() = when (this) {
    RequestStatus.Unavailable -> ServerStatus.BackendUnavailable
    RequestStatus.NotAwaiting -> ServerStatus.NotAwaiting
    is RequestStatus.Awaiting -> ServerStatus.Awaiting
}

internal fun statusFailure(e: Exception) = when (e) {
    is ClientException.Unreachable -> ServerStatus.Unreachable
    is ClientException.TimedOut -> ServerStatus.TimedOut
    else -> ServerStatus.Error(connectionFailure(e))
}

internal fun groupServers(servers: List<SavedServer>, status: (SavedServer) -> ServerStatus,
                          awaiting: (SavedServer) -> Boolean = { false }) =
    servers.groupBy {
        val section = status(it).section
        if (section == ServerSection.Outcome && awaiting(it)) ServerSection.Awaiting else section
    }.toSortedMap()

internal data class ServerTimes(val check: Long? = null, val attempt: Long? = null,
                               val outcome: Long? = null, val success: Long? = null)

internal data class RowTime(val meaning: String, val millis: Long)

internal fun relativeTime(millis: Long, now: Long): String {
    val seconds = (now - millis).coerceAtLeast(0) / 1000
    return when {
        seconds < 5 -> "Just now"
        seconds < 60 -> "${seconds}s ago"
        seconds < 3600 -> "${seconds / 60}m ago"
        seconds < 86400 -> "${seconds / 3600}h ago"
        else -> "${seconds / 86400}d ago"
    }
}

// All admission and publication happen on the main thread. A cancelled native read can
// return late. Revoking ownership before cancellation also suppresses its error handler.
internal class StatusChecks(
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val nextTick: suspend () -> Unit = { delay(30_000) },
) {
    private val slots = Semaphore(4)
    private class Read(val explicit: Boolean, pulled: Boolean, val requestedAt: Long) {
        lateinit var job: Job
        var startedAt: Long? = null
        var presenting by mutableStateOf(true)
        var pulled by mutableStateOf(pulled)
    }

    private val jobs = mutableStateMapOf<String, Read>()
    private val results = mutableStateMapOf<String, ServerStatus>()
    private val outcomes = mutableStateMapOf<String, UnlockResult>()
    private val times = mutableStateMapOf<String, ServerTimes>()

    fun times(key: String) = times[key] ?: ServerTimes()

    fun recordAttempt(key: String) {
        times[key] = times(key).copy(attempt = now())
    }

    fun rowTime(key: String, displayed: ServerStatus): RowTime? {
        val events = times(key)
        return when (displayed) {
            ServerStatus.Unlocking -> null
            ServerStatus.Pending -> jobs[key]?.let { RowTime("Status check requested", it.requestedAt) }
            visibleOutcome(key) -> events.outcome?.let { RowTime("Unlock outcome", it) }
            results[key] -> events.check?.let { RowTime("Last status check", it) }
            else -> null
        }
    }
    private val outcomeDeadlines = mutableStateMapOf<String, Long>()

    fun expireOutcomes() {
        val elapsed = elapsedMillis()
        for ((key, deadline) in outcomeDeadlines.toMap()) {
            if (elapsed >= deadline) outcomeDeadlines.remove(key)
        }
    }

    fun outcome(key: String) = outcomes[key]

    fun credentialRemovedAfterRejection(key: String) {
        val result = outcomes[key] ?: return
        if (result.native == uniffi.peerunlock_mobile.UnlockOutcome.NEW_REQUEST) {
            outcomes[key] = result.copy(detail = result.detail + " Saved passphrase removed.")
        }
    }

    fun recordCheckedStatus(check: UnlockStep.Checking, status: ServerStatus) {
        val key = check.server.key
        if (check.fallback == ManualFallback.Removed) outcomeDeadlines.remove(key)
        record(key, status, explicit = true)
    }

    fun visibleOutcome(key: String): ServerStatus? {
        val status = outcomes[key]?.status
        if (status == ServerStatus.Unconfirmed) return status
        val deadline = outcomeDeadlines[key] ?: return null
        return status.takeIf { elapsedMillis() < deadline }
    }

    fun displayedStatus(key: String, current: ServerStatus = get(key)): ServerStatus =
        if (current is ServerStatus.Error) current else visibleOutcome(key) ?: current

    fun recordOutcome(key: String, result: UnlockResult, at: Long? = now()) {
        record(key, null)
        outcomes[key] = result
        val events = times(key)
        times[key] = events.copy(outcome = at, success = if (result.status == ServerStatus.Unlocked) at else events.success)
        if (result.status == ServerStatus.Unconfirmed) outcomeDeadlines.remove(key)
        else outcomeDeadlines[key] = elapsedMillis() + 60_000
    }

    fun restoreInterruptedSubmission(servers: List<SavedServer>, marker: List<String>) {
        val target = servers.singleOrNull { marker == listOf(it.key, it.pin) } ?: return
        recordOutcome(target.key, UnlockResult(ServerStatus.Unconfirmed, UNCONFIRMED), at = null)
    }

    fun forgetOutcome(key: String) {
        outcomes.remove(key)
        times.remove(key)
        outcomeDeadlines.remove(key)
    }

    private fun publish(key: String, status: ServerStatus, explicit: Boolean) {
        if (explicit && outcomes[key]?.status == ServerStatus.Unlocked) outcomeDeadlines.remove(key)
        results[key] = status
        times[key] = times(key).copy(check = now())
        when (status) {
            ServerStatus.Awaiting, is ServerStatus.Error -> outcomeDeadlines.remove(key)
            ServerStatus.NotAwaiting, ServerStatus.BackendUnavailable ->
                if (outcomes[key]?.status != ServerStatus.Unlocked) outcomeDeadlines.remove(key)
            else -> Unit
        }
    }

    private var ticker: Job? = null
    private var batch = emptyList<Job>()
    // Remember gestures, never sessions or native requests, across foreground poll retirement.
    private var pendingPullAt: Long? = null
    private val pendingRows = mutableSetOf<String>()
    private var pullTimer: Job? = null
    private var showingPull by mutableStateOf(false)
    val pullRefreshing by derivedStateOf { showingPull && jobs.values.any { it.pulled } }

    fun rowProgress(key: String): Boolean {
        val read = jobs[key] ?: return false
        return read.presenting && !pullRefreshing && (read.explicit || (key !in results && visibleOutcome(key) == null))
    }

    operator fun get(key: String) = results[key] ?: when (jobs[key]?.presenting) {
        true -> ServerStatus.Checking
        false -> ServerStatus.Pending
        null -> ServerStatus.Unchecked
    }

    fun start(onTick: () -> Unit) {
        if (ticker != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (isActive) {
                onTick()
                nextTick()
            }
        }
        ticker = job
        job.start()
    }

    fun stop(keepExplicit: Boolean = false) {
        ticker?.cancel()
        ticker = null
        pullTimer?.cancel()
        pullTimer = null
        showingPull = false
        batch = emptyList()
        if (keepExplicit) {
            pendingRows.addAll(jobs.filterValues { it.explicit }.keys)
        } else {
            pendingRows.clear()
            pendingPullAt = null
        }
        val pending = jobs.values.toList()
        jobs.clear()
        pending.forEach { it.job.cancel() }
    }

    fun record(key: String, status: ServerStatus?, explicit: Boolean = false) {
        jobs.remove(key)?.job?.cancel()
        if (status == null) results.remove(key) else publish(key, status, explicit)
    }

    fun refreshAll(servers: List<SavedServer>, pulled: Boolean, failure: (Exception) -> ServerStatus,
                   read: suspend (SavedServer) -> ServerStatus) {
        if (ticker == null) {
            if (pulled) pendingPullAt = elapsedMillis()
            return
        }
        val pullAt = if (pulled) elapsedMillis() else pendingPullAt
        val wholeList = pullAt != null
        if (!wholeList && pendingRows.isEmpty() && batch.any { it.isActive }) return
        val explicitRows = pendingRows.toSet()
        pendingPullAt = null
        pendingRows.clear()
        if (pullAt != null && !pullRefreshing) {
            val remaining = (pullAt + STATUS_PRESENTATION_MS - elapsedMillis()).coerceAtLeast(0L)
            pullTimer?.cancel()
            pullTimer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                showingPull = remaining > 0
                delay(remaining)
                showingPull = false
            }
        }
        batch = servers.mapNotNull { server ->
            refresh(server.key, failure, explicit = wholeList || server.key in explicitRows, pulled = wholeList) { read(server) }
        }
    }

    fun tap(key: String, awaiting: Boolean, failure: (Exception) -> ServerStatus,
            read: suspend () -> ServerStatus, unlock: () -> Unit) {
        if (ticker == null) pendingRows.add(key)
        else if (awaiting && displayedStatus(key) != ServerStatus.Unlocked && this[key] == ServerStatus.Awaiting) unlock()
        else refresh(key, failure, read = read)
    }

    fun refresh(key: String, failure: (Exception) -> ServerStatus, explicit: Boolean = true,
                pulled: Boolean = false, read: suspend () -> ServerStatus): Job? {
        if (ticker == null) return null
        jobs[key]?.let { current ->
            val start = current.startedAt
            val compatible = current.explicit && (start == null || elapsedMillis() - start < EXPLICIT_COALESCING_MS)
            if (!explicit || compatible) {
                if (pulled) current.pulled = true
                return current.job
            }
            jobs.remove(key)
            current.job.cancel()
        }
        val owner = Read(explicit, pulled, requestedAt = now())
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Presentation includes queue time. Only execution time counts toward replacement.
            val indicator = launch(start = CoroutineStart.UNDISPATCHED) {
                delay(STATUS_PRESENTATION_MS)
                owner.presenting = false
            }
            try {
                val result = slots.withPermit {
                    owner.startedAt = elapsedMillis()
                    read()
                }
                if (isActive && jobs[key] === owner) publish(key, result, owner.explicit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ClientException.Cancelled) {
                // Native cancellation is not a completed reachability check.
            } catch (e: Exception) {
                if (isActive && jobs[key] === owner) {
                    val result = failure(e)
                    if (isActive && jobs[key] === owner) publish(key, result, owner.explicit)
                }
            } finally {
                if (jobs[key] === owner) jobs.remove(key)
                indicator.cancel()
            }
        }
        owner.job = job
        jobs[key] = owner
        job.start()
        return job
    }
}
