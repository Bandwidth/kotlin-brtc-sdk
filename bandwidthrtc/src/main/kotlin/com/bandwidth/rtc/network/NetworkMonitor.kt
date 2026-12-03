package com.bandwidth.rtc.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.bandwidth.rtc.util.Logger

/**
 * Observes default-network availability and interface transitions so resilient WebSocket
 * reconnection can wake immediately when connectivity returns and probe for half-open sockets
 * when the underlying network changes.
 */
internal interface NetworkMonitorInterface {
    fun start(onNetworkAvailable: () -> Unit, onNetworkChanged: () -> Unit)
    fun stop()
}

internal class AndroidNetworkMonitor(
    private val context: Context
) : NetworkMonitorInterface {

    private val lock = Any()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var initialized = false
    private var activeNetworkHandle: Long? = null

    override fun start(onNetworkAvailable: () -> Unit, onNetworkChanged: () -> Unit) {
        synchronized(lock) {
            if (networkCallback != null) return
            val cm = runCatching {
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull() ?: return

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val handle = network.networkHandle
                    val changed: Boolean
                    val shouldNotifyAvailable: Boolean
                    synchronized(lock) {
                        if (networkCallback == null) return
                        if (!initialized) {
                            initialized = true
                            activeNetworkHandle = handle
                            changed = false
                            shouldNotifyAvailable = false
                        } else {
                            changed = activeNetworkHandle != handle
                            activeNetworkHandle = handle
                            shouldNotifyAvailable = true
                        }
                    }
                    if (shouldNotifyAvailable) {
                        Logger.debug("Default network available (handle=$handle, changed=$changed)")
                        onNetworkAvailable()
                        if (changed) {
                            onNetworkChanged()
                        }
                    } else {
                        Logger.debug("Default network monitor initialized (handle=$handle)")
                    }
                }

                override fun onLost(network: Network) {
                    val handle = network.networkHandle
                    synchronized(lock) {
                        if (activeNetworkHandle == handle) {
                            activeNetworkHandle = null
                        }
                    }
                    Logger.debug("Default network lost (handle=$handle)")
                }
            }

            runCatching {
                cm.registerDefaultNetworkCallback(callback)
                connectivityManager = cm
                networkCallback = callback
                initialized = false
                activeNetworkHandle = null
            }.onFailure { error ->
                Logger.warn("Failed to register default network callback: ${error.message}")
            }
        }
    }

    override fun stop() {
        val cm: ConnectivityManager?
        val callback: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            cm = connectivityManager
            callback = networkCallback
            connectivityManager = null
            networkCallback = null
            initialized = false
            activeNetworkHandle = null
        }
        if (cm != null && callback != null) {
            runCatching { cm.unregisterNetworkCallback(callback) }
                .onFailure { error ->
                    Logger.debug("Failed to unregister default network callback: ${error.message}")
                }
        }
    }
}
