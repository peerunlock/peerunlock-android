package org.peerunlock.android

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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

internal class PeerModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val identity = IdentityStore(app)
    private val store = ServerStore(app)
    val unlock = UnlockFlow(saved.get<ArrayList<String>>("submission"))
    val statuses = mutableStateMapOf<String, String>()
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
    private var listVisible = true
    private var network: NetworkConfig? = null
    private var sessions: NetworkSessions? = null
    private var query: Job? = null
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
                storageError = null
            } catch (_: Exception) {
                servers = emptyList()
                storageError = "Could not read the server list."
            } finally {
                loading = false
            }
            refresh()
        }
    }

    fun save(original: SavedServer?, next: SavedServer, confirmed: Boolean) =
        changeServers { store.save(original, next, confirmed) }

    fun remove(server: SavedServer) = changeServers { store.remove(server) }

    private fun changeServers(change: () -> Unit) {
        if (loading || unlock.step != UnlockStep.Idle) return
        loading = true
        interrupt()
        viewModelScope.launch {
            try {
                servers = withContext(Dispatchers.IO) { change(); store.list() }
                storageError = null
            } catch (_: Exception) {
                servers = emptyList()
                storageError = "The server list could not be updated. Reload it before editing."
            } finally { loading = false }
            refresh()
        }
    }

    fun environment(active: Boolean, config: NetworkConfig?) {
        if (active == foreground && config == network) return
        foreground = active
        network = config
        interrupt()
        refresh()
    }

    private fun interrupt() {
        query?.cancel()
        query = null
        unlock.interrupt()
        if (unlock.step is UnlockStep.Sending) cancelling = true
        promptSession = null
        sessions?.retire()
        sessions = null
        statuses.clear()
    }

    fun showList(visible: Boolean) {
        if (listVisible == visible) return
        listVisible = visible
        if (visible) refresh() else interrupt()
    }

    private fun failure(e: Exception): String {
        if (e !is InaccessibleSeed) return connectionFailure(e)
        publicId = null
        identityError = true
        sessions?.retire()
        sessions = null
        return "Installation identity inaccessible"
    }

    private fun endpoints(): NetworkSessions? {
        val config = network ?: return null
        if (!foreground || publicId == null) return null
        return sessions ?: NetworkSessions(identity, config).also { sessions = it }
    }

    fun refresh() {
        if (!foreground || !listVisible || storageError != null || loading || unlock.step != UnlockStep.Idle) return
        query?.cancel()
        statuses.clear()
        if (servers.isEmpty()) return
        val pool = endpoints() ?: return
        query = viewModelScope.launch {
            for (server in servers) {
                statuses[server.key] = "Checking…"
                statuses[server.key] = try {
                    pool.session(server.direct != null).status(server.target()).label
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure(e)
                }
                if (identityError) break
            }
        }
    }

    fun status(server: SavedServer) = statuses[server.key] ?: when {
        network == null -> "No active network"
        else -> "Unchecked"
    }

    fun begin(server: SavedServer) {
        if (loading || !foreground || !listVisible || storageError != null || server !in servers || publicId == null) return
        val check = unlock.begin(server) ?: return
        query?.cancel()
        statuses.filterValues { it == "Checking…" }.keys.forEach(statuses::remove)
        val pool = endpoints()
        if (pool == null) {
            unlock.failed(check, "No active network")
            return
        }
        statuses[server.key] = "Checking…"
        query = viewModelScope.launch {
            try {
                val session = pool.session(server.direct != null)
                val status = session.status(check.target)
                if (unlock.step !== check) return@launch
                statuses[server.key] = status.label
                unlock.checked(check, status)
                if (unlock.step is UnlockStep.Prompt) promptSession = session
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = failure(e)
                statuses[server.key] = message
                unlock.failed(check, message)
            }
        }
    }

    fun submit(prompt: UnlockStep.Prompt, bytes: ByteArray) {
        try {
            val session = promptSession ?: return
            if (!foreground || bytes.size !in 1..255) return
            val sending = unlock.take(prompt) ?: return
            promptSession = null
            saved["submission"] = arrayListOf(prompt.check.server.name)
            // In this pinned binding, unlock lowers bytes synchronously before its first suspension.
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val message = sending.deliver(session, bytes)
                unlock.finish(sending, message)
                saved["submission"] = arrayListOf(prompt.check.server.name, message)
                statuses.remove(prompt.check.server.key)
                cancelling = false
            }
        } finally {
            bytes.fill(0)
        }
    }

    fun cancelSubmission() {
        if (unlock.step is UnlockStep.Sending && !cancelling) interrupt()
    }

    fun dismiss() {
        if (unlock.step is UnlockStep.Sending) return
        query?.cancel()
        promptSession = null
        unlock.dismiss()
        saved.remove<ArrayList<String>>("submission")
        refresh()
    }

    override fun onCleared() {
        interrupt()
        store.close()
        super.onCleared()
    }
}
