package org.peerunlock.android

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import javax.crypto.Cipher
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme

// Each prompt has a fresh cipher and signal. Only its own callback can complete its waiter.
internal fun matchesBiometricAuthorization(active: Deferred<*>?, owner: Deferred<*>,
                                           expectedCipher: Cipher, returnedCipher: Cipher?, biometric: Boolean) =
    active === owner && expectedCipher === returnedCipher && biometric

internal enum class PromptDecision { Authorized, Manual, Unavailable }
internal class BiometricUnavailable : Exception()
internal class ManualEntryRequested : Exception()

// A system prompt may deliver success before returning focus to the Activity.
internal suspend fun awaitBiometricResult(owner: Deferred<PromptDecision>, foreground: StateFlow<Boolean>, ready: () -> Boolean) {
    val decision = owner.await()
    foreground.first { it }
    if (!ready()) throw kotlinx.coroutines.CancellationException()
    when (decision) {
        PromptDecision.Authorized -> Unit
        PromptDecision.Manual -> throw ManualEntryRequested()
        PromptDecision.Unavailable -> throw BiometricUnavailable()
    }
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<PeerModel>()
    private val manager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    private var currentNetwork: Network? = null
    private var resumed = false
    private var top = false
    private val interactive = MutableStateFlow(false)
    private var promptOwner: CompletableDeferred<PromptDecision>? = null

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = detach(locked = true)
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isDeviceLocked

    internal fun ready() = resumed && top && !isFinishing && !isDestroyed && unlocked()

    internal fun matches(config: NetworkConfig): Boolean = manager.activeNetwork == config.network &&
        manager.getLinkProperties(config.network) == config.links

    internal suspend fun authorize(cipher: Cipher, server: SavedServer, saving: Boolean) {
        if (!ready() || promptOwner != null) throw kotlinx.coroutines.CancellationException()
        // Compose may still be detaching the entry or progress window. Give the host
        // focus before opening Android's prompt. Lifecycle cancellation still applies.
        interactive.first { it }
        if (!ready() || !hasWindowFocus() || promptOwner != null) throw kotlinx.coroutines.CancellationException()
        if (!getSystemService(KeyguardManager::class.java).isDeviceSecure) throw BiometricUnavailable()
        val signal = CancellationSignal()
        val result = CompletableDeferred<PromptDecision>()
        val prompt = BiometricPrompt.Builder(this)
            .setTitle(if (saving) "Save disk passphrase" else "Unlock disk")
            .setSubtitle(server.name)
            .setDescription(server.pin)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setConfirmationRequired(true)
            .setNegativeButton(if (saving) "Cancel" else "Enter passphrase", mainExecutor) { _, _ ->
                if (promptOwner === result && !result.isCompleted) {
                    if (saving) result.cancel() else result.complete(PromptDecision.Manual)
                }
            }.build()
        val crypto = BiometricPrompt.CryptoObject(cipher)
        promptOwner = result
        try {
            try {
                prompt.authenticate(crypto, signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                        val authorized = matchesBiometricAuthorization(promptOwner, result, cipher,
                            auth.cryptoObject?.cipher, auth.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
                        result.complete(if (authorized) PromptDecision.Authorized else PromptDecision.Unavailable)
                    }
                    override fun onAuthenticationError(code: Int, message: CharSequence) {
                        if (promptOwner !== result) return
                        if (code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                            code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED) result.cancel()
                        else result.complete(PromptDecision.Unavailable)
                    }
                })
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                throw BiometricUnavailable()
            }
            awaitBiometricResult(result, interactive) { promptOwner === result && ready() && hasWindowFocus() }
        } finally {
            promptOwner = null
            signal.cancel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Launcher extras are otherwise used as SavedStateHandle defaults by ComponentActivity.
        // Only Android-restored Activity state may supply the interrupted-submission marker.
        intent.replaceExtras(null as Bundle?)
        super.onCreate(savedInstanceState)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else {
                if (dark) darkColorScheme() else lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                PeerUnlockApp(model)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        interactive.value = ready() && hasWindowFocus()
        observeNetwork()
    }

    private fun observeNetwork() {
        if (!unlocked()) return detach(locked = true)
        if (callback == null) registerNetworkObserver()
        if (!model.foreground) {
            val network = manager.activeNetwork
            val config = network?.let { manager.getLinkProperties(it) }?.let { NetworkConfig(network, it) }
            currentNetwork = network
            model.environment(config, disconnected = network == null)
        }
    }

    private fun registerNetworkObserver() {
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (callback !== this || currentNetwork == network) return
                currentNetwork = network
                if (model.foreground) model.environment(null)
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (callback === this && currentNetwork == network && model.foreground) {
                    model.environment(NetworkConfig(network, properties))
                }
            }

            override fun onLost(network: Network) {
                if (callback !== this || currentNetwork != network) return
                currentNetwork = null
                if (model.foreground) model.environment(null, disconnected = true)
            }
        }
        callback = observer
        manager.registerDefaultNetworkCallback(observer, Handler(Looper.getMainLooper()))
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        top = isTopResumedActivity
        interactive.value = ready() && hasWindowFocus()
        if (!top && promptOwner == null) model.cancelEntry()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        interactive.value = hasFocus && ready()
        if (hasFocus && resumed && !model.foreground) observeNetwork()
    }

    override fun onUserLeaveHint() {
        model.cancelEntry()
        super.onUserLeaveHint()
    }

    private fun detach(locked: Boolean = false) {
        interactive.value = false
        callback?.let(manager::unregisterNetworkCallback)
        callback = null
        model.background(locked)
    }

    override fun onPause() {
        resumed = false
        interactive.value = false
        if (!unlocked()) detach(locked = true) else if (promptOwner == null) model.background()
        super.onPause()
    }

    override fun onStop() {
        detach()
        super.onStop()
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        super.onDestroy()
    }
}
