package org.peerunlock.android

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme

class MainActivity : ComponentActivity() {
    private val model by viewModels<PeerModel>()
    private val manager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Launcher extras are otherwise used as SavedStateHandle defaults by ComponentActivity.
        // Only Android-restored Activity state may supply a previous submission result.
        intent.replaceExtras(null as Bundle?)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                PeerUnlockApp(model)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.environment(true, null)
        val observer = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                if (callback !== this) return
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
                model.environment(true, null)
            }
        }
        callback = observer
        manager.registerDefaultNetworkCallback(observer, Handler(Looper.getMainLooper()))
    }

    override fun onStop() {
        callback?.let(manager::unregisterNetworkCallback)
        callback = null
        model.environment(false, null)
        super.onStop()
    }
}
