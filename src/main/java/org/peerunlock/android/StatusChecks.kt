package org.peerunlock.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.UnlockOutcome

private const val POLL_INTERVAL = 30_000L
private const val MANUAL_DEBOUNCE = 2_000L
// PeerUnlock v0.1.2 query(): sequential upper allowances, only after endpoint acquisition.
private const val CONNECT_MS = 20_000L
private const val REQUEST_MS = 5_000L

internal enum class ServerSection { Awaiting, Reachable, Unknown, Unreachable }

internal sealed class ServerStatus(val section: ServerSection, val label: String, val detail: String = label) {
    data object Awaiting : ServerStatus(ServerSection.Awaiting, "Awaiting unlock")
    data object NotAwaiting : ServerStatus(ServerSection.Reachable, "No pending unlock")
    data object BackendUnavailable : ServerStatus(ServerSection.Reachable, "Unlock unavailable")
    data object Unknown : ServerStatus(ServerSection.Unknown, "Unknown")
    sealed class UnreachableRow(section: ServerSection, detail: String) : ServerStatus(section, "Unreachable", detail)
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
    is CancellationException, is ClientException.Cancelled -> ServerStatus.Error("Status check cancelled")
    else -> ServerStatus.Error(connectionFailure(e))
}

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

internal data class CheckedStatus(val status: ServerStatus, val at: Long, val since: Long = at)

// Identity belongs to one admitted read, including any wait for its predecessor or endpoint.
internal class CheckProgress(val manualAt: Long?, private val elapsed: () -> Long) {
    var started by mutableStateOf<Long?>(null)
        private set
    var shakes by mutableIntStateOf(0)

    fun beginStatus() { started = elapsed() }
    fun fraction(): Float = started?.let {
        ((elapsed() - it).toFloat() / (CONNECT_MS + REQUEST_MS)).coerceIn(0f, 1f)
    } ?: 0f
}

internal class ServerRowState(val server: SavedServer, check: ServerCheck?, val history: UnlockHistory?,
                              environmentStatus: ServerStatus? = null) {
    val status = environmentStatus ?: check?.latest?.status ?: ServerStatus.Unknown
    val checkedAt = check?.latest?.at
    val observedSince = check?.latest?.since.takeIf { environmentStatus == null && status != ServerStatus.Unknown }
    val progress = check?.progress
    val awaitingPeriod = check?.awaitingPeriod.takeIf { status == ServerStatus.Awaiting }

    fun showRecentSuccess(now: Long): Boolean {
        val last = history ?: return false
        if (last.result.native != UnlockOutcome.OBSERVED_UNLOCKED || last.at <= 0 || last.at > now) return false
        return now - last.at < 60_000 &&
            (status == ServerStatus.Unknown || status == ServerStatus.NotAwaiting || status is ServerStatus.UnreachableRow)
    }
}

internal class AwaitingPresentation(private val period: Any) {
    var visible = true
    fun admits(current: Any?) = visible && current === period
}

internal class ServerCheck(val server: SavedServer) {
    var latest by mutableStateOf<CheckedStatus?>(null)
        private set
    var awaitingPeriod by mutableStateOf<Any?>(null)
        private set
    var progress by mutableStateOf<CheckProgress?>(null)
    var owner: Job? = null

    fun publish(status: ServerStatus, at: Long) {
        // Timeout and unreachable share one row state. Error details can change independently.
        val previous = latest?.takeIf {
            when (status) {
                is ServerStatus.UnreachableRow -> it.status is ServerStatus.UnreachableRow
                is ServerStatus.Error -> it.status is ServerStatus.Error
                else -> it.status == status
            }
        }
        latest = CheckedStatus(status, at, previous?.since ?: at)
        // Transaction Status can update the retained label while ordinary polling is suspended.
        awaitingPeriod = if (owner != null && status == ServerStatus.Awaiting) awaitingPeriod ?: Any() else null
    }

    fun suspendPolling(invalidate: Boolean = false) {
        val retired = owner
        owner = null
        progress = null
        if (invalidate) latest = null
        awaitingPeriod = null
        retired?.cancel()
    }
}

// Main-thread confined. Each job owns a single server's read and subsequent sleep.
// Replacing it revokes both publication and scheduling rights before cancellation.
internal class StatusChecks(
    private val scope: CoroutineScope,
    private val read: suspend CheckProgress.(SavedServer) -> ServerStatus,
    private val failure: (Exception) -> ServerStatus,
    private val elapsed: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val trace: (SavedServer, String) -> Unit = { _, _ -> },
) {
    private val slots = Semaphore(4)
    private val nativeReads = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val rows = mutableStateMapOf<String, ServerCheck>()
    private var lastGlobal: Long? = null

    operator fun get(key: String) = rows[key]

    fun reconcile(servers: List<SavedServer>, active: Boolean, suspended: String?) {
        val keys = servers.mapTo(mutableSetOf()) { it.key }
        for (key in rows.keys.toList()) if (key !in keys) forget(key)
        for (server in servers) {
            if (rows[server.key]?.server != server) {
                forget(server.key)
                rows[server.key] = ServerCheck(server)
            }
            val row = rows.getValue(server.key)
            if (!active || server.key == suspended) row.suspendPolling(invalidate = !active)
            else if (row.owner == null) start(row)
        }
    }

    fun forget(key: String) { rows.remove(key)?.suspendPolling() }
    fun stop() { rows.values.forEach { it.suspendPolling(invalidate = true) } }

    fun tap(server: SavedServer, intent: AwaitingPresentation?, unlock: () -> Unit) {
        val row = rows[server.key] ?: return
        if (row.server != server || row.owner == null) return
        if (intent == null) refresh(server.key)
        else if (intent.admits(row.awaitingPeriod)) unlock()
    }

    fun refresh(key: String) {
        val row = rows[key] ?: return
        if (row.owner == null) return
        val at = elapsed()
        val current = row.progress
        if (current?.manualAt != null && at - current.manualAt < MANUAL_DEBOUNCE) current.shakes++
        else start(row, at)
    }

    fun refreshAll() {
        val at = elapsed()
        if (lastGlobal?.let { at - it < MANUAL_DEBOUNCE } == true) return
        val active = rows.values.filter { it.owner != null }
        if (active.isEmpty()) return
        lastGlobal = at
        active.forEach { start(it, at) }
    }

    private fun start(row: ServerCheck, manualAt: Long? = null) {
        val old = row.owner
        row.owner = null
        row.progress = CheckProgress(manualAt, elapsed)
        old?.cancel()
        trace(row.server, if (manualAt == null) "automatic checker started" else "manual replacement accepted")
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            try {
                while (isActive && row.owner === owner) {
                    // Any other reader for this key has been logically retired. Wait for
                    // its settlement before taking a permit, even across an enrollment edit.
                    val progress = checkNotNull(row.progress)
                    val key = row.server.key
                    nativeReads[key]?.let {
                        trace(row.server, "waiting for retired read")
                        it.await()
                    }
                    val settled = CompletableDeferred<Unit>()
                    nativeReads[key] = settled
                    val next = try {
                        trace(row.server, "waiting for permit")
                        readOnce(row, owner, progress)
                    } finally {
                        nativeReads.remove(key)
                        settled.complete(Unit)
                        trace(row.server, "read settled")
                    }
                    if (row.owner !== owner) break
                    row.progress = null
                    sleep((next - elapsed()).coerceAtLeast(0))
                    if (row.owner === owner) row.progress = CheckProgress(null, elapsed)
                }
            } finally {
                trace(row.server, "checker ended")
                if (row.owner === owner) {
                    row.owner = null
                    row.progress = null
                }
            }
        }
        row.owner = job
        job.start()
    }

    private suspend fun readOnce(row: ServerCheck, owner: Job, progress: CheckProgress) = slots.withPermit {
        val next = elapsed() + POLL_INTERVAL
        val status = try {
            progress.read(row.server)
        } catch (e: Exception) {
            // A cancelled waiter must unwind. A failed/cancelled dependency can
            // also throw to a still-active waiter; that is a completed failed check.
            owner.ensureActive()
            if (row.owner === owner) {
                trace(row.server, "read failed")
                failure(e)
            } else null
        }
        if (row.owner === owner && status != null) {
            row.publish(status, now())
            trace(row.server, "published")
        }
        next
    }
}
