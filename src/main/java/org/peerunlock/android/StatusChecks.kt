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
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus

internal const val AWAITING_STABILIZATION_MS = 250L
private const val POLL_INTERVAL = 30_000L
private const val MANUAL_DEBOUNCE = 2_000L
private const val MANUAL_PROGRESS = 5_000L

internal enum class ServerSection { Awaiting, Reachable, Unknown, Unreachable }

internal sealed class ServerStatus(val section: ServerSection, val label: String, val detail: String = label) {
    data object Awaiting : ServerStatus(ServerSection.Awaiting, "Awaiting unlock")
    data object NotAwaiting : ServerStatus(ServerSection.Reachable, "No pending unlock")
    data object BackendUnavailable : ServerStatus(ServerSection.Reachable, "Unlock unavailable")
    data object Unchecked : ServerStatus(ServerSection.Unknown, "Unchecked")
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

internal data class CheckedStatus(val status: ServerStatus, val at: Long)

internal class ServerRowState(val server: SavedServer, check: ServerCheck?, val history: UnlockHistory?,
                              environmentStatus: ServerStatus? = null) {
    val status = environmentStatus ?: check?.latest?.status ?: ServerStatus.Unchecked
    val checkedAt = check?.latest?.at
    val inlineCheckedAt = checkedAt.takeIf { environmentStatus == null }
    val checking = check?.manualProgress == true
    val awaitingPeriod = check?.awaitingPeriod.takeIf { status == ServerStatus.Awaiting }
}

// One token per continuous Awaiting result. A newly placed row starts its own
// presentation interval even if this token has existed for a long time.
internal class AwaitingPresentation(private val period: Any, presentedAt: Long) {
    private val eligibleAt = presentedAt + AWAITING_STABILIZATION_MS
    var visible = true
    fun admits(current: Any?, elapsed: Long) = visible && current === period && elapsed >= eligibleAt
}

internal class ServerCheck(val server: SavedServer) {
    var latest by mutableStateOf<CheckedStatus?>(null)
        private set
    var awaitingPeriod by mutableStateOf<Any?>(null)
        private set
    var manualProgress by mutableStateOf(false)
    var owner: Job? = null
    var lastManual: Long? = null

    fun publish(status: ServerStatus, at: Long) {
        latest = CheckedStatus(status, at)
        // Transaction Status can update the retained label while ordinary polling is suspended.
        awaitingPeriod = if (owner != null && status == ServerStatus.Awaiting) awaitingPeriod ?: Any() else null
    }

    fun suspendPolling() {
        val retired = owner
        owner = null
        manualProgress = false
        awaitingPeriod = null
        retired?.cancel()
    }
}

// Main-thread confined. Each job owns a single server's read and subsequent sleep.
// Replacing it revokes both publication and scheduling rights before cancellation.
internal class StatusChecks(
    private val scope: CoroutineScope,
    private val read: suspend (SavedServer) -> ServerStatus,
    private val failure: (Exception) -> ServerStatus,
    private val elapsed: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val slots = Semaphore(4)
    private val nativeReads = mutableMapOf<String, Job>()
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
            if (!active || server.key == suspended) row.suspendPolling()
            else if (row.owner == null) start(row)
        }
    }

    fun forget(key: String) { rows.remove(key)?.suspendPolling() }
    fun stop() { rows.values.forEach { it.suspendPolling() } }

    fun tap(server: SavedServer, intent: AwaitingPresentation?, unlock: () -> Unit) {
        val row = rows[server.key] ?: return
        if (row.server != server || row.owner == null) return
        if (intent == null) refresh(server.key)
        else if (intent.admits(row.awaitingPeriod, elapsed())) unlock()
    }

    fun refresh(key: String) {
        val row = rows[key] ?: return
        val at = elapsed()
        if (row.owner != null && row.lastManual?.let { at - it < MANUAL_DEBOUNCE } != true) start(row, at)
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
        old?.cancel()
        row.manualProgress = manualAt != null
        if (manualAt != null) row.lastManual = manualAt
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            val indicator = manualAt?.let {
                launch {
                    sleep((it + MANUAL_PROGRESS - elapsed()).coerceAtLeast(0))
                    if (row.owner === owner) row.manualProgress = false
                }
            }
            try {
                while (isActive && row.owner === owner) {
                    // Any other reader for this key has been logically retired. Wait for
                    // its settlement before taking a permit, even across an enrollment edit.
                    val key = row.server.key
                    nativeReads[key]?.join()
                    nativeReads[key] = owner
                    val next = try {
                        readOnce(row, owner)
                    } finally {
                        nativeReads.remove(key)
                    }
                    if (row.owner !== owner) break
                    row.manualProgress = false
                    indicator?.cancel()
                    sleep((next - elapsed()).coerceAtLeast(0))
                }
            } finally {
                indicator?.cancel()
                if (row.owner === owner) {
                    row.owner = null
                    row.manualProgress = false
                }
            }
        }
        row.owner = job
        job.start()
    }

    private suspend fun readOnce(row: ServerCheck, owner: Job) = slots.withPermit {
        val next = elapsed() + POLL_INTERVAL
        val status = try {
            read(row.server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ClientException.Cancelled) {
            null
        } catch (e: Exception) {
            if (row.owner === owner) failure(e) else null
        }
        if (row.owner === owner && status != null) row.publish(status, now())
        next
    }
}
