package app.nubo.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.nubo.api.ApiException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.IOException

/** The network state of the phone, for work that must survive a tunnel or a change from Wi-Fi to mobile data. */
class Online {
    private val up = MutableStateFlow(true)

    /** Goes up with each change: a request that failed during a short gap can find the phone online again. */
    @Volatile
    private var changes = 0

    fun set(online: Boolean) {
        changes++
        up.value = online
    }

    /**
     * Follows the networks of the phone. Call once. The networks below a VPN, which a request asks for by default: a VPN
     * stays the default network when Wi-Fi and mobile data are gone.
     */
    fun follow(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        set(manager.activeNetwork != null)
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        manager.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            // The callbacks come one at a time, on one thread.
            private val networks = HashSet<Network>()

            override fun onAvailable(network: Network) {
                networks += network
                set(true)
            }

            override fun onLost(network: Network) {
                networks -= network
                set(networks.isNotEmpty())
            }
        })
    }

    /**
     * Runs [block] when there is a network, and runs it again when it failed because the network went away or changed.
     * [onWait]: before it waits for the next run. An answer of the server, also a refusal, is never a network error.
     */
    suspend fun <T> steady(onWait: () -> Unit = {}, block: suspend () -> T): T {
        while (true) {
            up.first { it }
            val before = changes
            try {
                return block()
            } catch (e: IOException) {
                if (e is ApiException || up.value && changes == before) throw e
            }
            onWait()
        }
    }
}
