package org.peerunlock.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uniffi.peerunlock_mobile.ClientSessionInterface
import uniffi.peerunlock_mobile.ClientException
import uniffi.peerunlock_mobile.RequestStatus
import uniffi.peerunlock_mobile.Server
import uniffi.peerunlock_mobile.UnlockOutcome

internal val RequestStatus.label get() = when (this) {
    RequestStatus.Unavailable -> "Backend unavailable"
    RequestStatus.NotAwaiting -> "Not awaiting unlock"
    is RequestStatus.Awaiting -> "Awaiting unlock"
}

internal const val UNCONFIRMED =
    "Delivery unconfirmed. The server may have unlocked. Check it independently before another attempt."

internal val UnlockOutcome.label get() = when (this) {
    UnlockOutcome.OBSERVED_UNLOCKED -> "The daemon observed the disk mapping open. Verify boot completion independently."
    UnlockOutcome.NEW_REQUEST -> "A new unlock request is pending. Start a fresh check before another attempt."
    UnlockOutcome.STALE -> "The selected request has expired or changed."
    UnlockOutcome.NO_PENDING -> "There is no pending unlock request."
    UnlockOutcome.BUSY -> "The backend is handling another attempt."
    UnlockOutcome.UNAVAILABLE -> "The unlock backend is unavailable."
    UnlockOutcome.UNSUPPORTED_PASSPHRASE -> "The backend cannot accept this passphrase."
    UnlockOutcome.UNKNOWN -> "The daemon reported an unknown outcome. The server may have unlocked. Check it independently."
    UnlockOutcome.DELIVERY_UNCONFIRMED -> UNCONFIRMED
}

// Never surface diagnostic strings from JNI or the input method.
internal fun connectionFailure(e: Exception): String = when (e) {
    is ClientException.IdentityVerification -> "Server identity verification failed"
    is ClientException.KeyExchange -> "Required key exchange verification failed"
    is ClientException.Unauthorized -> "Client authorization failed"
    is ClientException.InvalidPin -> "Invalid server ID"
    is ClientException.InvalidAddress -> "Invalid direct address"
    is ClientException.Cancelled -> "Cancelled"
    is ClientException.TimedOut -> "Connection timed out"
    is ClientException.Unreachable -> "Server unreachable"
    else -> "Connection failed"
}

internal sealed interface UnlockStep {
    data object Idle : UnlockStep
    class Checking(val server: SavedServer, val target: Server = server.target()) : UnlockStep
    class Prompt(val check: Checking, val request: ByteArray) : UnlockStep
    class Sending(val prompt: Prompt) : UnlockStep {
        suspend fun deliver(session: ClientSessionInterface, bytes: ByteArray): String = try {
            session.unlock(prompt.check.target, prompt.request, bytes).label
        } catch (e: ClientException) {
            // The library raises typed exceptions only before submission.
            "Passphrase was not submitted. ${connectionFailure(e)}."
        } catch (_: Exception) {
            UNCONFIRMED
        }
    }
    class Result(val name: String, val message: String) : UnlockStep
}

internal class UnlockFlow(restored: List<String>? = null) {
    var step: UnlockStep by mutableStateOf(
        restored?.firstOrNull()?.let { UnlockStep.Result(it, restored.getOrNull(1) ?: UNCONFIRMED) } ?: UnlockStep.Idle
    )
        private set

    fun begin(server: SavedServer): UnlockStep.Checking? {
        if (step != UnlockStep.Idle) return null
        return UnlockStep.Checking(server).also { step = it }
    }

    fun checked(check: UnlockStep.Checking, status: RequestStatus) {
        if (step !== check) return
        step = when (status) {
            is RequestStatus.Awaiting -> UnlockStep.Prompt(check, status.requestId.copyOf())
            else -> UnlockStep.Result(check.server.name, status.label)
        }
    }

    fun failed(check: UnlockStep.Checking, message: String) {
        if (step === check) step = UnlockStep.Result(check.server.name, message)
    }

    fun take(prompt: UnlockStep.Prompt): UnlockStep.Sending? {
        if (step !== prompt) return null
        return UnlockStep.Sending(prompt).also { step = it }
    }

    fun finish(sending: UnlockStep.Sending, message: String) {
        if (step === sending) step = UnlockStep.Result(sending.prompt.check.server.name, message)
    }

    fun interrupt() {
        when (val current = step) {
            is UnlockStep.Checking -> failed(current, "Check interrupted. Start a fresh unlock when ready.")
            is UnlockStep.Prompt -> step = UnlockStep.Result(current.check.server.name,
                "Entry cancelled. Start a fresh unlock when ready.")
            else -> Unit // The original native submission owns its phase-specific result.
        }
    }

    fun dismiss() {
        if (step !is UnlockStep.Sending) step = UnlockStep.Idle
    }
}
