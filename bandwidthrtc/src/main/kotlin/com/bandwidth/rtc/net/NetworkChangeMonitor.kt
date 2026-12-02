package com.bandwidth.rtc.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.bandwidth.rtc.util.Logger

/**
 * Reports a new default network becoming available: a handover, or a network coming back. A
 * network going away is not reported; the loss of the connection itself is (G6 O-7).
 */
internal interface NetworkChangeMonitor {
    /** [onChange] is called with a short description each time a new default network is available. */
    fun start(onChange: (String) -> Unit)
    fun stop()
}

/**
 * The socket to the gateway is bound to the network it was opened on. After a Wi-Fi to cellular
 * handover OkHttp only notices the dead socket at its next ping, up to a minute later, so the change
 * is reported here and the session recovers straight away.
 */
internal class AndroidNetworkChangeMonitor(private val context: Context) : NetworkChangeMonitor {

    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var current: Network? = null

    @Volatile
    private var registered = false

    override fun start(onChange: (String) -> Unit) {
        stop()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = current
                current = network
                // The first callback after registering reports the network already in use. Any
                // later one is a new default network, including one coming back after a loss,
                // and a pending recovery attempt should start on it at once.
                if (!registered) {
                    registered = true
                    return
                }
                if (previous != network) {
                    onChange("default network changed")
                }
            }

            override fun onLost(network: Network) {
                // Only remembered: with no network there is nothing to recover onto yet, and the
                // socket's own failure reports the lost connection. The next network to become
                // available is reported above.
                if (network == current) {
                    current = null
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            callback = cb
        } catch (e: Exception) {
            // Without ACCESS_NETWORK_STATE (or on a device that refuses), loss is still detected
            // when the socket fails; recovery only starts later.
            Logger.warn("Network change monitoring unavailable: ${e.message}")
        }
    }

    override fun stop() {
        val cb = callback ?: return
        callback = null
        current = null
        registered = false
        try {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            Logger.warn("Failed to stop network change monitoring: ${e.message}")
        }
    }
}
