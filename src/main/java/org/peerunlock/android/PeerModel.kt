package org.peerunlock.android

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import android.security.keystore.KeyPermanentlyInvalidatedException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.delay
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
private const val BACKGROUND_GRACE_MS = 2_000L
private const val POLL_TAG = "PeerUnlockPoll"

internal class PassphraseEntry(val server: SavedServer, val local: Boolean, val canSave: Boolean, val replaces: Boolean,
                               val warning: String? = null, val notice: String? = null)

internal class OperationProgress(val serverName: String, val message: String, val waitingForResult: Boolean = false)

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
    private val store = ServerStore(app, legacyPending = saved.get<ArrayList<String>>("pendingTarget"))
    val unlock = UnlockFlow()
    private val checks = StatusChecks(viewModelScope, ::readStatus, ::failure, SystemClock::elapsedRealtime, trace = ::tracePoll)

    private var history by mutableStateOf(emptyMap<String, UnlockHistory>())
    private var sensitiveServer by mutableStateOf<String?>(null)
    val working get() = sensitiveServer != null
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
    var foreground by mutableStateOf(false)
        private set
    var dialog by mutableStateOf<ListDialog?>(null)
        private set
    private var network: NetworkConfig? = null
    private var disconnected by mutableStateOf(false)
    private var pollSessions: NetworkSessions? = null
    private var retirement: Job? = null
    private var retireAt = Long.MAX_VALUE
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
    var entry by mutableStateOf<PassphraseEntry?>(null)
        private set
    var progress by mutableStateOf<OperationProgress?>(null)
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
        stopPolling()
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
                sensitiveLock.withLock {
                    val (entries, outcomes) = withContext(Dispatchers.IO) { store.list() to store.history() }
                    history = outcomes
                    servers = entries
                    readCredentials()
                    cleanKeys()
                }
                saved.remove<ArrayList<String>>("pendingTarget")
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

    fun save(original: SavedServer?, next: SavedServer, confirmed: Boolean) =
        changeServers(next.key, clearCredential = original != null && original.pin != next.pin) { store.save(original, next, confirmed) }

    fun remove(server: SavedServer) = changeServers(server.key, clearCredential = true) { store.remove(server) }

    private fun changeServers(key: String, clearCredential: Boolean, change: () -> Unit) {
        if (loading || working || unlock.step != UnlockStep.Idle) return
        loading = true
        dialog = null
        checks.forget(key)
        viewModelScope.launch {
            try {
                sensitiveLock.withLock {
                    val entries = withContext(Dispatchers.IO) { change(); store.list() }
                    if (clearCredential) history = history - key
                    servers = entries
                    if (clearCredential) {
                        try {
                            withContext(Dispatchers.IO) { diskKeys.remove(key) }
                        } catch (_: Exception) {
                            dialog = ListDialog.Notice("Server updated", "Biometric key cleanup is incomplete.")
                        }
                    }
                    readCredentials()
                }
                storageError = null
            } catch (_: Exception) {
                servers = emptyList()
                storageError = "The server list could not be updated. Reload it before editing."
            } finally { loading = false }
            updatePolling()
        }
    }

    fun background(locked: Boolean = false) {
        if (foreground) {
            foreground = false
            checks.stop()
            interrupt()
            if (!locked && pollSessions != null) {
                retireAt = SystemClock.elapsedRealtime() + BACKGROUND_GRACE_MS
                retirement = viewModelScope.launch {
                    delay(BACKGROUND_GRACE_MS)
                    retirePool()
                }
            }
        }
        // Screen-off can follow both pause and stop.
        if (locked) retirePool()
    }

    fun environment(config: NetworkConfig?, disconnected: Boolean = false) {
        // A pending link-properties callback is not evidence that every server lost reachability.
        this.disconnected = disconnected
        if (foreground && config == network) return
        // A delayed Main callback must not extend the grace period.
        if (config != network || SystemClock.elapsedRealtime() >= retireAt) {
            stopPolling()
            if (foreground) interrupt()
        } else {
            retirement?.cancel()
            retirement = null
            if (pollSessions != null) tracePoll(null, "ordinary pool reused")
        }
        retireAt = Long.MAX_VALUE
        foreground = true
        network = config
        updatePolling()
    }

    private fun interrupt() {
        unlock.interrupt()
        if (unlock.step is UnlockStep.Sending) cancelling = true else operation?.cancel()
        retireTransaction()
    }

    private fun stopPolling() {
        checks.stop()
        retirePool()
    }

    private fun retirePool() {
        retirement?.cancel()
        retirement = null
        if (pollSessions != null) tracePoll(null, "ordinary pool retired")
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
        if (loading || !foreground) return
        val config = network
        val active = config != null && publicId != null && storageError == null && servers.isNotEmpty()
        tracePoll(null, "reconcile foreground=$foreground network=${config != null} identity=${publicId != null} ready=$active targetHeld=${sensitiveServer != null}")
        if (active && pollSessions == null) {
            pollSessions = NetworkSessions(identity, checkNotNull(config))
            tracePoll(null, "ordinary pool created")
        }
        checks.reconcile(servers, active, sensitiveServer)
        if (!active) retirePool()
    }

    fun refreshAll() {
        if (foreground && !working && !loading && dialog == null) checks.refreshAll()
    }

    private suspend fun readStatus(progress: CheckProgress, server: SavedServer): ServerStatus {
        val pool = checkNotNull(pollSessions)
        tracePoll(server, "acquired permit, awaiting endpoint")
        val endpoint = pool.session(server.direct != null)
        tracePoll(server, "calling native status")
        val target = server.target()
        progress.beginStatus()
        return pool.status(endpoint, target).rowStatus
    }

    // Opt-in qualification trace. The list position is local to the current enrollment list.
    private fun tracePoll(server: SavedServer?, event: String) {
        if (Log.isLoggable(POLL_TAG, Log.DEBUG)) {
            val row = server?.let { servers.indexOf(it) }
            Log.d(POLL_TAG, if (row == null) event else "row=$row $event")
        }
    }

    fun row(server: SavedServer) = ServerRowState(server, checks[server.key], history[server.key], when {
        identityError -> ServerStatus.Error("Identity inaccessible")
        disconnected -> ServerStatus.Error("No active network")
        else -> null
    })

    fun diagnostics(server: SavedServer): String {
        val row = row(server)
        val format = DateFormat.getDateTimeInstance()
        fun line(label: String, millis: Long?) = millis?.let { "$label: ${format.format(Date(it))}" }
        return listOfNotNull("Disk unlock previously observed after submission of the saved passphrase.".takeIf { credentialStates?.get(server.key) == true },
            row.history?.result?.detail, "Latest status: ${row.status.detail}",
            line("Last status check", row.checkedAt), line("Last unlock outcome", row.history?.at)).joinToString("\n")
    }

    fun tap(activity: MainActivity, server: SavedServer, intent: AwaitingPresentation?) {
        if (!foreground || working || loading || dialog != null || !activity.ready()) return
        checks.tap(server, intent) {
            if (network?.let(activity::matches) == true) runSensitive(activity, server) { unlockServer(activity, server) }
        }
    }

    private fun runSensitive(activity: MainActivity, server: SavedServer, block: suspend () -> Unit) {
        if (working || loading || !activity.ready() || !sensitiveLock.tryLock()) return
        sensitiveServer = server.key
        checks[server.key]?.suspendPolling()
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
                progress = null
                withContext(NonCancellable) {
                    try { readCredentials() } finally {
                        sensitiveLock.unlock()
                        sensitiveServer = null
                        operation = null
                        updatePolling()
                    }
                }
            }
        }
        operation = owner
        owner.start()
    }

    fun manage(activity: MainActivity, server: SavedServer, disable: Boolean) {
        if ((dialog as? ListDialog.Editor)?.original != server || credentialStates == null) return
        runSensitive(activity, server) {
            dialog = null
            if (disable) {
                progress = OperationProgress(server.name, "Removing saved passphrase…")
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
        progress = OperationProgress(server.name, "Preparing to save the passphrase…")
        withContext(Dispatchers.IO) {
            credentials.save(server, replace) { cipher ->
                withContext(Dispatchers.Main.immediate) {
                    progress = null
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
        val transaction = NetworkSessions(identity, config, transaction = true)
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
                    progress = OperationProgress(server.name, "Checking for an unlock request…")
                    session = transaction.session(server.direct != null)
                    val status = transaction.status(session, check.target)
                    currentCoroutineContext().ensureActive()
                    check(unlock.step === check)
                    checks[server.key]?.publish(status.rowStatus, System.currentTimeMillis())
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
                        progress = OperationProgress(server.name, "Preparing biometric authorization…")
                        val record = withContext(Dispatchers.IO) { store.envelope(server.key) }
                        val cipher = withContext(Dispatchers.IO) { diskKeys.prepareUnlock(server.key, record) }
                        progress = null
                        activity.authorize(cipher, server, saving = false)
                        cipher.updateAAD(credentialAad(server))
                        decrypted = cipher.doFinal(record.ciphertext)
                        credentialUsed = true
                    } else {
                        progress = null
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
                    if (unlock.step === check && error !is ClientException.Cancelled) {
                        checks[server.key]?.publish(failure(error), System.currentTimeMillis())
                    }
                    return null
                }
                val fallback = preparationFailure(server, error, openingSaved)
                if (!activity.ready()) fallback.storageIssue?.let { dialog = ListDialog.Notice(server.name, it) }
                unlock.interrupt()
                return fallback
            }

            if (unlock.step !is UnlockStep.Prompt) return null
            currentCoroutineContext().ensureActive()
            fun authorized() = activity.ready() && (!credentialUsed || activity.hasWindowFocus()) &&
                activity.matches(config) && SystemClock.elapsedRealtime() < expiresAt
            if (!authorized()) return null
            val bytes = decrypted ?: input?.bytes ?: return null
            return submitChecked(activity, session, prompt, bytes, credentialUsed, ::authorized)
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
                                      bytes: ByteArray, credentialUsed: Boolean, authorized: () -> Boolean): ManualFallback? {
        val server = prompt.check.server
        val sending = unlock.take(prompt) ?: return null
        try {
            // Commit uncertainty before crossing the JNI submission boundary. Even a
            // cold start with no Activity bundle must not resurrect a previous success.
            val uncertain = UnlockHistory(UnlockResult.Unconfirmed, System.currentTimeMillis())
            val previous = history[server.key]
            try {
                withContext(Dispatchers.IO) { store.setHistory(server, uncertain) }
            } catch (_: Exception) {
                dialog = ListDialog.Notice(server.name, "Could not record the attempt. The passphrase was not submitted.")
                return null
            }
            if (cancelling || !authorized()) {
                bytes.fill(0)
                try {
                    withContext(Dispatchers.IO) { store.setHistory(server, previous) }
                } catch (_: Exception) {
                    history = history + (server.key to uncertain)
                    dialog = ListDialog.Notice(server.name, "The passphrase was not submitted. Could not restore the previous outcome.")
                }
                return null
            }
            // The saved-credential checks above require Activity window focus. Show the
            // focusable settlement dialog only once delivery can proceed without yielding.
            progress = OperationProgress(server.name, "Waiting for the unlock result…", waitingForResult = true)
            val result = sending.deliver(session, bytes)
            val last = UnlockHistory(result, System.currentTimeMillis())
            try {
                withContext(Dispatchers.IO) { store.setHistory(server, last) }
                history = history + (server.key to last)
            } catch (_: Exception) {
                history = history + (server.key to uncertain)
                dialog = ListDialog.Notice(server.name, "Could not save the unlock result. " + result.detail)
            }
            val retry = if (credentialUsed) applyOutcome(server, result.native) else null
            return retry.takeIf { !cancelling && activity.ready() }
        } finally {
            progress = null
            unlock.finish(sending)
            cancelling = false
        }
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

    fun cancelHandoff() {
        // The Activity owns Back between dialog windows, including the durable write
        // before delivery. interrupt() lets a Sending owner handle that cancellation.
        if (working && entry == null && progress == null && !cancelling) interrupt()
    }

    fun cancelProgress(shown: OperationProgress) {
        if (progress !== shown) return
        if (shown.waitingForResult) {
            if (unlock.step is UnlockStep.Sending && !cancelling) interrupt()
        } else cancelEntry()
    }

    fun dismissEntry(request: PassphraseEntry) {
        if (entry === request) cancelEntry()
    }

    override fun onCleared() {
        foreground = false
        stopPolling()
        interrupt()
        val pending = operation
        if (pending == null) store.close() else pending.invokeOnCompletion { store.close() }
        super.onCleared()
    }
}
