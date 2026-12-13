package org.peerunlock.android

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uniffi.peerunlock_mobile.ClientSessionInterface
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.Server
import uniffi.peerunlock_mobile.UnlockOutcome

internal sealed class UnlockResult(val label: String, val detail: String, val code: String) {
    class Reported(val outcome: UnlockOutcome) : UnlockResult(when (outcome) {
        UnlockOutcome.OBSERVED_UNLOCKED -> "Successful"
        UnlockOutcome.NEW_REQUEST -> "Still locked"
        UnlockOutcome.UNKNOWN, UnlockOutcome.DELIVERY_UNCONFIRMED -> "Unconfirmed"
        UnlockOutcome.NO_PENDING -> "No pending unlock"
        UnlockOutcome.STALE -> "Request changed"
        UnlockOutcome.BUSY -> "Another attempt in progress"
        UnlockOutcome.UNAVAILABLE -> "Unlock unavailable"
        UnlockOutcome.UNSUPPORTED_PASSPHRASE -> "Unsupported passphrase"
    }, outcome.label, outcome.name)

    class NotSubmitted(reason: String) : UnlockResult("Not submitted", "Passphrase was not submitted. $reason.", "NOT_SUBMITTED/$reason")
    data object Unconfirmed : UnlockResult("Unconfirmed", UNCONFIRMED, "UNCONFIRMED")

    val native get() = (this as? Reported)?.outcome

    companion object {
        fun decode(code: String): UnlockResult = when {
            code == "UNCONFIRMED" -> Unconfirmed
            code.startsWith("NOT_SUBMITTED/") -> NotSubmitted(code.substringAfter('/'))
            else -> Reported(UnlockOutcome.valueOf(code))
        }
    }
}

internal data class UnlockHistory(val result: UnlockResult, val at: Long)

internal const val UNCONFIRMED =
    "Delivery unconfirmed. The server may have unlocked. Check it independently before another attempt."

internal val UnlockOutcome.label get() = when (this) {
    UnlockOutcome.OBSERVED_UNLOCKED -> "Disk unlock observed. Boot completion is unverified."
    UnlockOutcome.NEW_REQUEST -> "The server reported another pending passphrase request."
    UnlockOutcome.STALE -> "This request expired or changed."
    UnlockOutcome.NO_PENDING -> "No pending unlock request."
    UnlockOutcome.BUSY -> "Another attempt is in progress."
    UnlockOutcome.UNAVAILABLE -> "Unlock backend unavailable."
    UnlockOutcome.UNSUPPORTED_PASSPHRASE -> "The backend cannot accept this passphrase."
    UnlockOutcome.UNKNOWN -> "Outcome unknown. The server may have unlocked. Check it independently before another attempt."
    UnlockOutcome.DELIVERY_UNCONFIRMED -> UNCONFIRMED
}

// Never surface diagnostic strings from JNI or the input method.
internal fun connectionFailure(e: Exception): String = when (e) {
    is ClientException.IdentityVerification -> "Server identity verification failed"
    is ClientException.KeyExchange -> "Required key exchange verification failed"
    is ClientException.Unauthorized -> "Client authorization failed"
    is ClientException.UnexpectedAddress -> "Unexpected server address"
    is ClientException.InvalidResponse -> "Invalid server response"
    is ClientException.InvalidRequestId -> "Invalid unlock request ID"
    is ClientException.InvalidPrivateKey -> "Invalid installation identity"
    is ClientException.InvalidDns -> "Invalid DNS configuration"
    is ClientException.Endpoint -> "Could not open the network endpoint"
    is ClientException.Interrupted -> "Connection interrupted"
    is ClientException.InvalidPassphrase -> "Invalid passphrase"
    is ClientException.InvalidPin -> "Invalid server ID"
    is ClientException.InvalidAddress -> "Invalid direct address"
    is ClientException.Cancelled -> "Cancelled"
    is ClientException.ShutdownFailed -> "Network session cleanup failed"
    is ClientException.TimedOut -> "Connection timed out"
    is ClientException.Unreachable -> "Server unreachable"
    else -> "Connection failed"
}

internal enum class ManualFallback(val warning: String? = null, val notice: String? = null) {
    Manual,
    Removed("The saved passphrase may be incorrect. It has been removed."),
    Authentication(notice = "Biometric authentication is unavailable. Enter the disk passphrase."),
    Unsupported(notice = "The backend cannot accept this passphrase. Enter another or replace it in Details."),
    Unusable(notice = "Unusable saved passphrase removed. Enter the disk passphrase."),
    ReadFailed(notice = "Could not read the saved passphrase. Manual entry is available."),
    SaveFailed(notice = "Could not save the passphrase. Manual entry is available."),
    RemovalFailed(notice = "Could not remove the unusable saved passphrase."),
    CleanupIncomplete(notice = "Biometric key cleanup is incomplete. Manual entry is available.");

    val storageIssue get() = when (this) {
        ReadFailed, SaveFailed, RemovalFailed, CleanupIncomplete -> notice
        else -> null
    }
}

internal sealed interface UnlockStep {
    data object Idle : UnlockStep
    class Checking(val server: SavedServer, val target: Server = server.target(), val fallback: ManualFallback? = null) : UnlockStep
    class Prompt(val check: Checking, val request: ByteArray) : UnlockStep
    class Sending(val prompt: Prompt) : UnlockStep {
        suspend fun deliver(session: ClientSessionInterface, bytes: ByteArray): UnlockResult = coroutineScope {
            // Enter on Main without queuing after authorization. The pinned binding copies
            // into its RustBuffer before suspension. Only resumptions move to IO.
            val delivery = try {
                async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { nativeResult(session, bytes) }
            } finally {
                bytes.fill(0)
            }
            delivery.await()
        }

        private suspend fun nativeResult(session: ClientSessionInterface, bytes: ByteArray): UnlockResult = try {
            UnlockResult.Reported(session.unlock(prompt.check.target, prompt.request, bytes))
        } catch (_: ClientException.ShutdownFailed) {
            // Only shutdown declares this failure. It would prove nothing about delivery.
            UnlockResult.Unconfirmed
        } catch (e: ClientException) {
            // The library raises typed exceptions only before submission.
            UnlockResult.NotSubmitted(connectionFailure(e))
        } catch (_: Exception) {
            UnlockResult.Unconfirmed
        }
    }
}

internal val UnlockStep.entryServer: SavedServer? get() = when (this) {
    is UnlockStep.Checking -> server
    is UnlockStep.Prompt -> check.server
    UnlockStep.Idle, is UnlockStep.Sending -> null
}

internal class UnlockFlow {
    var step: UnlockStep by mutableStateOf(UnlockStep.Idle)
        private set

    suspend fun attempts(server: SavedServer, active: () -> Boolean,
                         attempt: suspend (UnlockStep.Checking) -> ManualFallback?) {
        var fallback: ManualFallback? = null
        while (active()) {
            val check = begin(server, fallback) ?: return
            // A fallback is a new authenticated check. It can only open manual entry.
            fallback = attempt(check) ?: return
        }
    }

    fun begin(server: SavedServer, fallback: ManualFallback? = null): UnlockStep.Checking? {
        if (step != UnlockStep.Idle) return null
        return UnlockStep.Checking(server, fallback = fallback).also { step = it }
    }

    fun checked(check: UnlockStep.Checking, status: RequestStatus) {
        if (step !== check) return
        step = when (status) {
            is RequestStatus.Awaiting -> UnlockStep.Prompt(check, status.requestId.copyOf())
            else -> UnlockStep.Idle
        }
    }

    fun take(prompt: UnlockStep.Prompt): UnlockStep.Sending? {
        if (step !== prompt) return null
        return UnlockStep.Sending(prompt).also { step = it }
    }

    fun finish(sending: UnlockStep.Sending): Boolean {
        if (step !== sending) return false
        step = UnlockStep.Idle
        return true
    }

    fun interrupt() {
        // Only the native submission can settle Sending.
        if (step !is UnlockStep.Sending) step = UnlockStep.Idle
    }
}
