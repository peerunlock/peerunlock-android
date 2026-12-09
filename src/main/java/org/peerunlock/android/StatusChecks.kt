package org.peerunlock.android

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

internal enum class ServerSection { Active, Awaiting, Outcome, Reachable, Unknown, Unreachable }

internal sealed class ServerStatus(val section: ServerSection, val label: String) {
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
    data object NotAwaiting : ServerStatus(ServerSection.Reachable, "Not awaiting unlock")
    data object BackendUnavailable : ServerStatus(ServerSection.Reachable, "Unlock unavailable")
    data object Unchecked : ServerStatus(ServerSection.Unknown, "Unchecked")
    data object Checking : ServerStatus(ServerSection.Unknown, "Checking…")
    data object Unreachable : ServerStatus(ServerSection.Unreachable, "Not reachable")
    data object TimedOut : ServerStatus(ServerSection.Unknown, "Connection timed out")
    class Error(message: String) : ServerStatus(ServerSection.Unknown, message)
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
    private val elapsedMillis: () -> Long = now,
    private val nextTick: suspend () -> Unit = { delay(30_000) },
) {
    private val slots = Semaphore(4)
    private class Read(val job: Job, explicit: Boolean) {
        var explicit by mutableStateOf(explicit)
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

    fun visibleOutcome(key: String): ServerStatus? {
        val status = outcomes[key]?.status
        return status.takeIf { it == ServerStatus.Unconfirmed || key in outcomeDeadlines }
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

    private fun publish(key: String, status: ServerStatus) {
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
    var pullRefreshing by mutableStateOf(false)
        private set

    fun isChecking(key: String) = key in jobs

    fun rowProgress(key: String): Boolean {
        val read = jobs[key] ?: return false
        return !pullRefreshing && (read.explicit || (key !in results && visibleOutcome(key) == null))
    }

    operator fun get(key: String) = results[key] ?: if (isChecking(key)) ServerStatus.Checking else ServerStatus.Unchecked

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

    fun stop() {
        ticker?.cancel()
        ticker = null
        batch = emptyList()
        val pending = jobs.values.toList()
        jobs.clear()
        pending.forEach { it.job.cancel() }
        pullRefreshing = false
    }

    fun record(key: String, status: ServerStatus?) {
        jobs.remove(key)?.job?.cancel()
        if (status == null) results.remove(key) else publish(key, status)
    }

    fun refreshAll(servers: List<SavedServer>, pulled: Boolean, failure: (Exception) -> ServerStatus,
                   read: suspend (SavedServer) -> ServerStatus) {
        if (ticker == null) return
        if (batch.none { it.isActive }) {
            batch = servers.mapNotNull { server -> refresh(server.key, failure, explicit = false) { read(server) } }
        }
        if (pulled) pullRefreshing = jobs.isNotEmpty()
    }

    fun refresh(key: String, failure: (Exception) -> ServerStatus, explicit: Boolean = true,
                read: suspend () -> ServerStatus): Job? {
        if (ticker == null) return null
        jobs[key]?.let {
            if (explicit) it.explicit = true
            return it.job
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try {
                val result = slots.withPermit { read() }
                if (isActive && jobs[key]?.job === owner) publish(key, result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ClientException.Cancelled) {
                // Native cancellation is not a completed reachability check.
            } catch (e: Exception) {
                if (isActive && jobs[key]?.job === owner) {
                    val result = failure(e)
                    if (isActive && jobs[key]?.job === owner) publish(key, result)
                }
            } finally {
                if (jobs[key]?.job === owner) jobs.remove(key)
                if (jobs.isEmpty()) pullRefreshing = false
            }
        }
        jobs[key] = Read(job, explicit)
        job.start()
        return job
    }
}
