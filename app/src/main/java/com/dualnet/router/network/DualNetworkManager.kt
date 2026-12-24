package com.dualnet.router.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkStatus(
    val wifiConnected: Boolean = false,
    val cellularConnected: Boolean = false,
    val wifiInterface: String? = null,
    val cellularInterface: String? = null
)

/**
 * Requests and holds both Wi-Fi and Cellular networks open simultaneously
 * so Android does not tear down mobile data while Wi-Fi is active.
 */
class DualNetworkManager(context: Context) {

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    var wifiNetwork: Network? = null
        private set

    @Volatile
    var cellularNetwork: Network? = null
        private set

    private val _status = MutableStateFlow(NetworkStatus())
    val status: StateFlow<NetworkStatus> = _status.asStateFlow()

    private var registered = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiNetwork = network
            updateStatus()
            Log.d(TAG, "Wi-Fi available: $network")
        }

        override fun onLost(network: Network) {
            if (wifiNetwork == network) {
                wifiNetwork = null
                updateStatus()
                Log.d(TAG, "Wi-Fi lost")
            }
        }
    }

    private val cellularCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            cellularNetwork = network
            updateStatus()
            Log.d(TAG, "Cellular available: $network")
        }

        override fun onLost(network: Network) {
            if (cellularNetwork == network) {
                cellularNetwork = null
                updateStatus()
                Log.d(TAG, "Cellular lost")
            }
        }
    }

    fun start() {
        if (registered) return
        registered = true

        val wifiReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cellularReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        try {
            cm.requestNetwork(wifiReq, wifiCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request Wi-Fi network", e)
        }

        try {
            cm.requestNetwork(cellularReq, cellularCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request Cellular network", e)
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        try {
            cm.unregisterNetworkCallback(wifiCallback)
        } catch (_: Exception) {
        }
        try {
            cm.unregisterNetworkCallback(cellularCallback)
        } catch (_: Exception) {
        }
        wifiNetwork = null
        cellularNetwork = null
        _status.value = NetworkStatus()
    }

    private fun updateStatus() {
        val wifiIf = wifiNetwork?.let { runCatching { cm.getLinkProperties(it)?.interfaceName }.getOrNull() }
        val cellIf = cellularNetwork?.let { runCatching { cm.getLinkProperties(it)?.interfaceName }.getOrNull() }
        _status.value = NetworkStatus(
            wifiConnected = wifiNetwork != null,
            cellularConnected = cellularNetwork != null,
            wifiInterface = wifiIf,
            cellularInterface = cellIf
        )
    }

    companion object {
        private const val TAG = "DualNetworkManager"
    }
}
