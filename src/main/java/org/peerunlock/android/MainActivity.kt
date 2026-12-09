package org.peerunlock.android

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

class MainActivity : ComponentActivity() {
    private val model by viewModels<PeerModel>()
    private val manager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Launcher extras are otherwise used as SavedStateHandle defaults by ComponentActivity.
        // Only Android-restored Activity state may supply the interrupted-submission marker.
        intent.replaceExtras(null as Bundle?)
        super.onCreate(savedInstanceState)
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
        if (callback != null) return
        model.environment(true, null, disconnected = manager.activeNetwork == null)
        val observer = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                if (callback !== this || current == network) return
                current = network
                model.environment(true, null)
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (callback === this && current == network) {
                    model.environment(true, NetworkConfig(network, properties))
                }
            }

            override fun onLost(network: Network) {
                if (callback !== this || current != network) return
                current = null
                model.environment(true, null, disconnected = true)
            }
        }
        callback = observer
        manager.registerDefaultNetworkCallback(observer, Handler(Looper.getMainLooper()))
    }

    override fun onPause() {
        callback?.let(manager::unregisterNetworkCallback)
        callback = null
        model.environment(false, null)
        super.onPause()
    }
}
