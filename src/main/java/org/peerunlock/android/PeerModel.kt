package org.peerunlock.android

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.peerunlock_mobile.ClientSession
import uniffi.peerunlock_mobile.ClientException
import java.text.DateFormat
import java.util.Date

internal sealed interface ListDialog {
    data object Identity : ListDialog
    class Editor(val original: SavedServer?) : ListDialog
    class Remove(val server: SavedServer) : ListDialog
}

internal class PeerModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val identity = IdentityStore(app)
    private val store = ServerStore(app)
    val unlock = UnlockFlow()
    private val checks = StatusChecks(viewModelScope, elapsedMillis = SystemClock::elapsedRealtime)

    fun expireSuccesses() = checks.expireSuccesses()
    var servers by mutableStateOf(emptyList<SavedServer>())
        private set
    var publicId by mutableStateOf<String?>(null)
        private set
    var identityError by mutableStateOf(false)
        private set
    var storageError by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var cancelling by mutableStateOf(false)
        private set
    private var foreground = false
    var dialog by mutableStateOf<ListDialog?>(null)
        private set
    val pullRefreshing get() = checks.pullRefreshing
    private var network: NetworkConfig? = null
    private var disconnected by mutableStateOf(false)
    private var pollSessions: NetworkSessions? = null
    private var unlockSessions: NetworkSessions? = null
    private var unlockCheck: Job? = null
    private var promptSession: ClientSession? = null

    init { reload() }

    fun reload(create: Boolean = false) {
        if (loading) return
        interrupt()
        loading = true
        viewModelScope.launch {
            try {
                publicId = withContext(Dispatchers.IO) {
                    if (create) identity.create() else identity.publicIdentity()
                }
                identityError = false
            } catch (_: Exception) {
                publicId = null
                identityError = true
            }
            try {
                servers = withContext(Dispatchers.IO) { store.list() }
                restoreInterruptedSubmission()
                storageError = null
            } catch (_: Exception) {
                servers = emptyList()
                storageError = "Could not read the server list."
            } finally {
                loading = false
            }
            updatePolling()
        }
    }

    private fun restoreInterruptedSubmission() {
        val marker = saved.remove<ArrayList<String>>("pendingTarget") ?: return
        checks.restoreInterruptedSubmission(servers, marker)
    }

    fun save(original: SavedServer?, next: SavedServer, confirmed: Boolean) =
        changeServers(next.key, clearOutcome = original?.pin != next.pin) { store.save(original, next, confirmed) }

    fun remove(server: SavedServer) = changeServers(server.key, clearOutcome = true) { store.remove(server) }

    private fun changeServers(key: String, clearOutcome: Boolean, change: () -> Unit) {
        if (loading || unlock.step != UnlockStep.Idle) return
        loading = true
        dialog = null
        interrupt()
        checks.record(key, null)
        viewModelScope.launch {
            try {
                servers = withContext(Dispatchers.IO) { change(); store.list() }
                if (clearOutcome) checks.forgetOutcome(key)
                storageError = null
            } catch (_: Exception) {
                servers = emptyList()
                storageError = "The server list could not be updated. Reload it before editing."
            } finally { loading = false }
            updatePolling()
        }
    }

    fun environment(active: Boolean, config: NetworkConfig?, disconnected: Boolean = false) {
        // A pending link-properties callback is not evidence that every server lost reachability.
        if (active) this.disconnected = disconnected
        if (active == foreground && config == network) return
        foreground = active
        network = config
        interrupt()
        updatePolling()
    }

    private fun interrupt(reportEntryCancellation: Boolean = true) {
        unlockCheck?.cancel()
        unlockCheck = null
        val entry = unlock.step as? UnlockStep.Prompt
        if (reportEntryCancellation && entry != null) checks.recordOutcome(entry.check.server.key,
            UnlockResult(ServerStatus.NotSubmitted, "Entry cancelled before submission."))
        unlock.interrupt()
        if (unlock.step is UnlockStep.Sending) cancelling = true
        promptSession = null
        unlockSessions?.retire()
        unlockSessions = null
        stopPolling()
    }

    private fun stopPolling() {
        checks.stop()
        pollSessions?.retire()
        pollSessions = null
    }

    fun showDialog(next: ListDialog?) {
        if (unlock.step != UnlockStep.Idle) return
        dialog = next
    }

    private fun failure(e: Exception): ServerStatus {
        if (e !is InaccessibleSeed) return statusFailure(e)
        publicId = null
        identityError = true
        stopPolling()
        return ServerStatus.Error("Installation identity inaccessible")
    }

    private fun updatePolling() {
        val config = network
        if (!foreground || config == null || loading || storageError != null ||
            publicId == null || servers.isEmpty() || unlock.step != UnlockStep.Idle) {
            stopPolling()
            return
        }
        if (pollSessions == null) pollSessions = NetworkSessions(identity, config)
        checks.start { refreshAll() }
    }

    fun refreshAll(pulled: Boolean = false) {
        val pool = pollSessions ?: return
        checks.refreshAll(servers, pulled, ::failure) { server ->
            pool.session(server.direct != null).status(server.target()).rowStatus
        }
    }

    fun checking(server: SavedServer) = checks.rowProgress(server.key)

    fun awaiting(server: SavedServer) = reachability(server) == ServerStatus.Awaiting

    fun rowTime(server: SavedServer, status: ServerStatus) = checks.rowTime(server.key, status)

    fun diagnostics(server: SavedServer): String {
        val times = checks.times(server.key)
        val format = DateFormat.getDateTimeInstance()
        fun line(label: String, millis: Long?) = millis?.let { "$label: ${format.format(Date(it))}" }
        return listOfNotNull(checks.outcome(server.key)?.detail, "Latest status: ${reachability(server).label}",
            line("Last status check", times.check), line("Last unlock attempt", times.attempt),
            line("Last unlock outcome", times.outcome.takeUnless { checks.outcome(server.key)?.status == ServerStatus.Unlocked }),
            line("Last successful unlock", times.success)).joinToString("\n")
    }

    fun status(server: SavedServer): ServerStatus {
        val sending = unlock.step as? UnlockStep.Sending
        if (sending?.prompt?.check?.server == server) return ServerStatus.Unlocking
        return checks.visibleOutcome(server.key) ?: reachability(server)
    }

    private fun reachability(server: SavedServer): ServerStatus = when {
        identityError -> ServerStatus.Error("Identity inaccessible")
        publicId == null -> ServerStatus.Unchecked
        disconnected -> ServerStatus.Error("No active network")
        else -> checks[server.key]
    }

    fun tap(server: SavedServer, awaiting: Boolean) {
        val pool = pollSessions ?: return
        if (server !in servers) return
        if (!awaiting || !this.awaiting(server)) {
            checks.refresh(server.key, ::failure) {
                pool.session(server.direct != null).status(server.target()).rowStatus
            }
            return
        }
        val config = network ?: return
        val check = unlock.begin(server) ?: return
        stopPolling()
        // Retirement cancels pending work on a session. Give the transaction its own
        // session so even a late poll shutdown cannot cancel the fresh check or send.
        val transaction = NetworkSessions(identity, config)
        unlockSessions = transaction
        unlockCheck = viewModelScope.launch {
            try {
                val session = transaction.session(server.direct != null)
                val status = session.status(check.target)
                if (unlock.step !== check) return@launch
                checks.record(server.key, status.rowStatus)
                unlock.checked(check, status)
                if (unlock.step is UnlockStep.Prompt) promptSession = session else endTransaction()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (unlock.step !== check) return@launch
                val message = failure(e)
                if (e !is ClientException.Cancelled && e !is InaccessibleSeed) checks.record(server.key, message)
                unlock.interrupt()
                endTransaction()
            }
        }
    }

    fun submit(prompt: UnlockStep.Prompt, bytes: ByteArray) {
        try {
            val session = promptSession ?: return
            if (!foreground || bytes.size !in 1..255) return
            val sending = unlock.take(prompt) ?: return
            checks.recordAttempt(prompt.check.server.key)
            promptSession = null
            saved["pendingTarget"] = arrayListOf(prompt.check.server.key, prompt.check.server.pin)
            // In this pinned binding, unlock lowers bytes synchronously before its first suspension.
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val result = sending.deliver(session, bytes)
                if (unlock.finish(sending)) {
                    checks.recordOutcome(prompt.check.server.key, result)
                    saved.remove<ArrayList<String>>("pendingTarget")
                    cancelling = false
                    endTransaction()
                }
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun endTransaction() {
        promptSession = null
        unlockSessions?.retire()
        unlockSessions = null
        updatePolling()
    }

    fun cancelSubmission() {
        if (unlock.step is UnlockStep.Sending && !cancelling) interrupt()
    }

    fun dismiss() {
        if (unlock.step is UnlockStep.Sending) return
        interrupt(reportEntryCancellation = false)
        updatePolling()
    }

    override fun onCleared() {
        interrupt()
        store.close()
        super.onCleared()
    }
}
