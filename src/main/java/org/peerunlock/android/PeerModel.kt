package org.peerunlock.android

import android.app.Application
import android.os.SystemClock
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import android.security.keystore.KeyPermanentlyInvalidatedException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import uniffi.peerunlock_mobile.UnlockOutcome
import kotlinx.coroutines.CancellationException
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
    class Notice(val title: String, val message: String) : ListDialog
    class Remove(val server: SavedServer) : ListDialog
}

// Includes initialization and work settling after the previous Activity's destruction.
private val sensitiveLock = Mutex()
private const val ENTRY_TIMEOUT = 120_000L

internal class PassphraseEntry(val server: SavedServer, val local: Boolean, val canSave: Boolean, val replaces: Boolean,
                               val warning: String? = null, val notice: String? = null)

internal fun UnlockStep.Prompt.manualEntry(replaces: Boolean, canSave: Boolean, notice: String? = check.fallback?.notice) =
    PassphraseEntry(check.server, local = false, canSave = canSave, replaces = replaces, warning = check.fallback?.warning, notice = notice)

internal class EntryInput(val request: PassphraseEntry) {
    val choice = CompletableDeferred<Boolean>()
    var bytes: ByteArray? = null
        private set

    fun accept(input: ByteArray, save: Boolean) {
        if (choice.isCompleted || input.size !in 1..255 || (save && !request.canSave) || (request.local && !save)) {
            input.fill(0)
            return
        }
        bytes = input
        choice.complete(save)
    }

    fun clear() {
        choice.cancel()
        bytes?.fill(0)
        bytes = null
    }
}

internal class PeerModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val identity = IdentityStore(app)
    private val store = ServerStore(app)
    val unlock = UnlockFlow()
    private val checks = StatusChecks(viewModelScope, elapsedMillis = SystemClock::elapsedRealtime)

    fun expireOutcomes() = checks.expireOutcomes()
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
    private val diskKeys = DiskKeys()
    private val credentials = Credentials(store, diskKeys)
    private var inputOwner: EntryInput? = null

    fun enter(activity: MainActivity, request: PassphraseEntry, bytes: ByteArray, save: Boolean) {
        val owner = inputOwner
        if (entry !== request || owner?.request !== request || !activity.ready()) {
            bytes.fill(0)
            return
        }
        owner.accept(bytes, save)
    }

    private suspend fun readEntry(owner: EntryInput): Boolean {
        inputOwner = owner
        entry = owner.request
        try {
            return owner.choice.await()
        } finally {
            entry = null
            inputOwner = null
        }
    }
    private var operation: Job? = null
    var working by mutableStateOf(false)
        private set
    var entry by mutableStateOf<PassphraseEntry?>(null)
        private set
    var activityLabel by mutableStateOf<String?>(null)
        private set
    var credentialStates by mutableStateOf<Map<String, Boolean>?>(null)
        private set

    private suspend fun readCredentials() {
        credentialStates = try {
            withContext(Dispatchers.IO) { store.credentialStates() }
        } catch (_: Exception) {
            // Details displays unavailable settings when this read fails.
            null
        }
    }

    private suspend fun cleanKeys() {
        try {
            withContext(Dispatchers.IO) { credentials.cleanup() }
        } catch (_: Exception) {
            dialog = ListDialog.Notice("Biometric key cleanup", "Could not finish removing unused biometric keys.")
        }
    }

    init { reload() }

    fun reload(create: Boolean = false) {
        if (loading || working) return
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
                sensitiveLock.withLock {
                    readCredentials()
                    cleanKeys()
                }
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
        changeServers(next.key, clearOutcome = original != null && original.pin != next.pin) { store.save(original, next, confirmed) }

    fun remove(server: SavedServer) = changeServers(server.key, clearOutcome = true) { store.remove(server) }

    private fun changeServers(key: String, clearOutcome: Boolean, change: () -> Unit) {
        if (loading || working || unlock.step != UnlockStep.Idle) return
        loading = true
        dialog = null
        interrupt()
        checks.record(key, null)
        viewModelScope.launch {
            try {
                sensitiveLock.withLock {
                    servers = withContext(Dispatchers.IO) { change(); store.list() }
                    if (clearOutcome) {
                        try {
                            withContext(Dispatchers.IO) { diskKeys.remove(key) }
                        } catch (_: Exception) {
                            dialog = ListDialog.Notice("Server updated", "Biometric key cleanup is incomplete.")
                        }
                    }
                    readCredentials()
                }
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
        val entry = unlock.step as? UnlockStep.Prompt
        if (reportEntryCancellation && entry != null && entry.check.fallback != ManualFallback.Removed) checks.recordOutcome(entry.check.server.key,
            UnlockResult(ServerStatus.NotSubmitted, "Entry cancelled before submission."))
        unlock.interrupt()
        if (unlock.step is UnlockStep.Sending) cancelling = true else operation?.cancel()
        unlockSessions?.retire()
        unlockSessions = null
        stopPolling()
    }

    private fun stopPolling() {
        checks.stop(keepExplicit = foreground)
        pollSessions?.retire()
        pollSessions = null
    }

    fun showDialog(next: ListDialog?) {
        if (working || loading || unlock.step != UnlockStep.Idle) return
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
        if (!foreground || config == null || loading || working || storageError != null ||
            publicId == null || servers.isEmpty() || unlock.step != UnlockStep.Idle) {
            stopPolling()
            return
        }
        if (pollSessions == null) pollSessions = NetworkSessions(identity, config)
        checks.start { refreshAll() }
    }

    fun refreshAll(pulled: Boolean = false) {
        if (!foreground || publicId == null) return
        checks.refreshAll(servers, pulled, ::failure, ::readStatus)
    }

    private suspend fun readStatus(server: SavedServer): ServerStatus {
        val pool = checkNotNull(pollSessions)
        return pool.session(server.direct != null).status(server.target()).rowStatus
    }

    fun checking(server: SavedServer) = checks.rowProgress(server.key)

    fun awaiting(server: SavedServer) = reachability(server) == ServerStatus.Awaiting

    fun rowTime(server: SavedServer, status: ServerStatus) = checks.rowTime(server.key, status)

    fun diagnostics(server: SavedServer): String {
        val times = checks.times(server.key)
        val format = DateFormat.getDateTimeInstance()
        fun line(label: String, millis: Long?) = millis?.let { "$label: ${format.format(Date(it))}" }
        return listOfNotNull("Disk unlock previously observed after submission of the saved passphrase.".takeIf { credentialStates?.get(server.key) == true },
            checks.outcome(server.key)?.detail, "Latest status: ${reachability(server).detail}",
            line("Last status check", times.check), line("Last unlock attempt", times.attempt),
            line("Last unlock outcome", times.outcome.takeUnless { checks.outcome(server.key)?.status == ServerStatus.Unlocked }),
            line("Last successful unlock", times.success)).joinToString("\n")
    }

    fun status(server: SavedServer): ServerStatus {
        val sending = unlock.step as? UnlockStep.Sending
        if (sending?.prompt?.check?.server == server) return ServerStatus.Unlocking
        return checks.displayedStatus(server.key, reachability(server))
    }

    private fun reachability(server: SavedServer): ServerStatus = when {
        identityError -> ServerStatus.Error("Identity inaccessible")
        publicId == null -> ServerStatus.Unchecked
        disconnected -> ServerStatus.Error("No active network")
        else -> checks[server.key]
    }

    fun tap(activity: MainActivity, server: SavedServer, awaiting: Boolean) {
        if (server !in servers || dialog != null || !foreground || loading) return
        if (working && status(server) != ServerStatus.Unlocked) return
        checks.tap(server.key, awaiting, ::failure,
            read = { readStatus(server) },
            unlock = { runSensitive(activity, server) { unlockServer(activity, server) } })
    }

    // Called on the main thread for the original window and for a recreated Activity
    // while its retained operation is settling. Cleanup also completes on the main thread.
    fun protectWindowDuringOperation(window: Window) {
        val owner = operation ?: return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        owner.invokeOnCompletion { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    private fun runSensitive(activity: MainActivity, server: SavedServer, block: suspend () -> Unit) {
        if (working || loading || !activity.ready() || !sensitiveLock.tryLock()) return
        working = true
        stopPolling()
        // A submitted native call owns settlement even when the ViewModel is cleared.
        val owner = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (_: IncompleteKeyCleanup) {
                dialog = ListDialog.Notice(server.name, "Biometric key cleanup is incomplete.")
            } catch (_: TimeoutCancellationException) {
                dialog = ListDialog.Notice(server.name, "Authorization expired. Start a new attempt.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: android.security.keystore.UserNotAuthenticatedException) {
                dialog = ListDialog.Notice(server.name, "Biometric authentication is unavailable.")
            } catch (_: BiometricUnavailable) {
                dialog = ListDialog.Notice(server.name, "Biometric authentication is unavailable.")
            } catch (_: Exception) {
                dialog = ListDialog.Notice(server.name, "Could not access saved passphrase storage.")
            } finally {
                unlock.interrupt()
                retireTransaction()
                activityLabel = null
                withContext(NonCancellable) {
                    try { readCredentials() } finally {
                        sensitiveLock.unlock()
                        working = false
                        operation = null
                        updatePolling()
                    }
                }
            }
        }
        operation = owner
        protectWindowDuringOperation(activity.window)
        owner.start()
    }

    fun manage(activity: MainActivity, server: SavedServer, disable: Boolean) {
        if ((dialog as? ListDialog.Editor)?.original != server || credentialStates == null) return
        runSensitive(activity, server) {
            dialog = null
            if (disable) {
                activityLabel = "Removing saved passphrase…"
                try {
                    withContext(Dispatchers.IO) { credentials.forget(server.key) }
                } catch (_: IncompleteKeyCleanup) {
                    dialog = ListDialog.Notice(server.name, "Saved passphrase removed. Biometric key cleanup is incomplete.")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    dialog = ListDialog.Notice(server.name, "Could not remove the saved passphrase.")
                }
            } else withTimeout(ENTRY_TIMEOUT) {
                val replace = withContext(Dispatchers.IO) { store.verification(server.key) != null }
                val input = EntryInput(PassphraseEntry(server, local = true, canSave = true, replaces = replace))
                try {
                    readEntry(input)
                    saveAuthorized(activity, server, input.bytes!!, replace)
                } finally {
                    input.clear()
                }
            }
        }
    }

    private suspend fun saveAuthorized(activity: MainActivity, server: SavedServer, bytes: ByteArray, replace: Boolean) {
        if (!activity.ready()) throw CancellationException()
        activityLabel = "Saving passphrase on this device…"
        withContext(Dispatchers.IO) {
            credentials.save(server, replace) { cipher ->
                withContext(Dispatchers.Main.immediate) {
                    activity.authorize(cipher, server, saving = true)
                    if (!activity.ready()) throw CancellationException()
                    cipher.updateAAD(credentialAad(server))
                    Envelope(cipher.iv, cipher.doFinal(bytes)).also {
                        check(it.nonce.size == 12 && it.ciphertext.size == bytes.size + 16)
                    }
                }
            }
        }
    }

    private fun retireTransaction() {
        unlockSessions?.retire()
        unlockSessions = null
    }

    private suspend fun unlockServer(activity: MainActivity, server: SavedServer) {
        unlock.attempts(server, active = activity::ready) { check ->
            val config = network ?: run {
                check.fallback?.storageIssue?.let { dialog = ListDialog.Notice(server.name, it) }
                return@attempts null
            }
            try {
                unlockAttempt(activity, config, check)
            } finally {
                retireTransaction()
            }
        }
    }

    private suspend fun unlockAttempt(activity: MainActivity, config: NetworkConfig,
                                      check: UnlockStep.Checking): ManualFallback? {
        val server = check.server
        val expiresAt = SystemClock.elapsedRealtime() + ENTRY_TIMEOUT
        val transaction = NetworkSessions(identity, config)
        unlockSessions = transaction
        var input: EntryInput? = null
        var decrypted: ByteArray? = null
        var openingSaved = false
        var credentialUsed = false
        lateinit var session: ClientSession
        lateinit var prompt: UnlockStep.Prompt
        try {
            try {
                withTimeout(ENTRY_TIMEOUT) {
                    activityLabel = "Checking server…"
                    session = transaction.session(server.direct != null)
                    val status = session.status(check.target)
                    currentCoroutineContext().ensureActive()
                    check(unlock.step === check)
                    checks.recordCheckedStatus(check, status.rowStatus)
                    unlock.checked(check, status)
                    prompt = unlock.step as? UnlockStep.Prompt ?: return@withTimeout
                    val enrolled = try {
                        withContext(Dispatchers.IO) { store.verification(server.key) != null }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                    if (enrolled == true && check.fallback == null) {
                        openingSaved = true
                        activityLabel = "Authorizing disk unlock…"
                        val record = withContext(Dispatchers.IO) { store.envelope(server.key) }
                        val cipher = withContext(Dispatchers.IO) { diskKeys.prepareUnlock(server.key, record) }
                        activity.authorize(cipher, server, saving = false)
                        cipher.updateAAD(credentialAad(server))
                        decrypted = cipher.doFinal(record.ciphertext)
                        credentialUsed = true
                    } else {
                        activityLabel = null
                        val notice = listOfNotNull(check.fallback?.notice,
                            "Could not read biometric settings. Manual entry is available.".takeIf { enrolled == null })
                            .joinToString("\n").ifEmpty { null }
                        val request = prompt.manualEntry(enrolled == true, enrolled != null && biometricAvailable(activity), notice)
                        val owner = EntryInput(request)
                        input = owner
                        val save = readEntry(owner)
                        if (save) {
                            saveAuthorized(activity, server, owner.bytes!!, request.replaces)
                            credentialUsed = true
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Wipe before any potentially slow local failure handling.
                input?.clear()
                decrypted?.fill(0)
                if (unlock.step !is UnlockStep.Prompt) {
                    if (error !is ClientException.Cancelled) checks.recordCheckedStatus(check, failure(error))
                    return null
                }
                val fallback = preparationFailure(server, error, openingSaved)
                if (!activity.ready()) fallback.storageIssue?.let { dialog = ListDialog.Notice(server.name, it) }
                unlock.interrupt()
                return fallback
            }

            if (unlock.step !is UnlockStep.Prompt) return null
            currentCoroutineContext().ensureActive()
            if (!activity.ready() || (credentialUsed && !activity.hasWindowFocus()) ||
                SystemClock.elapsedRealtime() >= expiresAt || !activity.matches(config)) {
                checks.recordOutcome(server.key, UnlockResult(ServerStatus.NotSubmitted,
                    "Authorization expired or the activity or network changed before submission."))
                return null
            }
            val bytes = decrypted ?: input?.bytes ?: return null
            return submitChecked(activity, session, prompt, bytes, credentialUsed)
        } finally {
            // A failed or interrupted fresh Status may never open the fallback entry.
            if (input == null) check.fallback?.storageIssue?.let { dialog = ListDialog.Notice(server.name, it) }
            input?.clear()
            decrypted?.fill(0)
            entry = null
        }
    }

    private suspend fun preparationFailure(server: SavedServer, error: Exception, openingSaved: Boolean): ManualFallback {
        val unusable = error is KeyPermanentlyInvalidatedException || error is AEADBadTagException || error is UnusableCredential
        return when {
            error is ManualEntryRequested -> ManualFallback.Manual
            error is BiometricUnavailable || error is android.security.keystore.UserNotAuthenticatedException -> ManualFallback.Authentication
            error is IncompleteKeyCleanup -> ManualFallback.CleanupIncomplete
            openingSaved && unusable -> try {
                withContext(Dispatchers.IO) { credentials.forget(server.key) }
                ManualFallback.Unusable
            } catch (_: IncompleteKeyCleanup) {
                ManualFallback.CleanupIncomplete
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ManualFallback.RemovalFailed
            }
            openingSaved -> ManualFallback.ReadFailed
            else -> ManualFallback.SaveFailed
        }
    }

    private suspend fun submitChecked(activity: MainActivity, session: ClientSession, prompt: UnlockStep.Prompt,
                                      bytes: ByteArray, credentialUsed: Boolean): ManualFallback? {
        val server = prompt.check.server
        val sending = unlock.take(prompt) ?: return null
        activityLabel = null
        checks.recordAttempt(server.key)
        saved["pendingTarget"] = arrayListOf(server.key, server.pin)
        val result = sending.deliver(session, bytes)
        checks.recordOutcome(server.key, result)
        saved.remove<ArrayList<String>>("pendingTarget")
        val retry = if (credentialUsed) applyOutcome(server, result.native) else null
        if (retry == ManualFallback.Removed) checks.credentialRemovedAfterRejection(server.key)
        val fallback = retry.takeIf { !cancelling && activity.ready() }
        unlock.finish(sending)
        cancelling = false
        return fallback
    }

    private suspend fun applyOutcome(server: SavedServer, outcome: UnlockOutcome?): ManualFallback? {
        try {
            withContext(Dispatchers.IO) { credentials.applyOutcome(server, outcome) }
        } catch (_: IncompleteKeyCleanup) {
            dialog = ListDialog.Notice(server.name, "Saved passphrase removed. Biometric key cleanup is incomplete.")
            return null
        } catch (_: Exception) {
            dialog = ListDialog.Notice(server.name, "Could not update the saved credential after submission.")
            return null
        }
        return when (outcome) {
            UnlockOutcome.NEW_REQUEST -> ManualFallback.Removed
            UnlockOutcome.UNSUPPORTED_PASSPHRASE -> ManualFallback.Unsupported
            else -> null
        }
    }

    fun cancelEntry() {
        if (working && unlock.step !is UnlockStep.Sending) interrupt()
    }

    fun cancelSubmission() {
        if (unlock.step is UnlockStep.Sending && !cancelling) interrupt()
    }

    fun dismissEntry(request: PassphraseEntry) {
        if (entry === request) dismiss()
    }

    fun dismiss() {
        if (unlock.step is UnlockStep.Sending) return
        interrupt(reportEntryCancellation = false)
        updatePolling()
    }

    override fun onCleared() {
        interrupt()
        val pending = operation
        if (pending == null) store.close() else pending.invokeOnCompletion { store.close() }
        super.onCleared()
    }
}
