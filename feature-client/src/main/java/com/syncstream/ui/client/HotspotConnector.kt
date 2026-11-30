package com.syncstream.ui.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi

private const val TAG = "HotspotConnector"
private const val TIMEOUT_MS = 60_000

/**
 * Connects this device to the master's local-only hotspot on Android 10+.
 *
 * [WifiNetworkSpecifier] shows the system's "connect to this Wi-Fi network" dialog; after the user
 * approves, the request is kept registered for the whole guest session and the process is bound to
 * the hotspot so signaling and WebRTC use it even when the device also has a normal Wi-Fi/mobile
 * connection. [disconnect] releases the request and the binding.
 */
internal class HotspotConnector(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callback: ConnectivityManager.NetworkCallback? = null

    fun connect(
        ssid: String,
        passphrase: String?,
        security: String?,
        onResult: (Boolean) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onResult(false)
            return
        }
        disconnect()

        val specifier = buildSpecifier(ssid, passphrase, security)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        var settled = false
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Bind on every (re)connect: after a transient loss the request can come back
                // without a new app-facing result.
                runCatching { connectivityManager.bindProcessToNetwork(network) }
                    .onFailure { Log.w(TAG, "bindProcessToNetwork failed", it) }
                if (settled) return
                settled = true
                mainHandler.post { onResult(true) }
            }

            override fun onUnavailable() {
                if (settled) return
                settled = true
                mainHandler.post {
                    releaseRequest()
                    onResult(false)
                }
            }

            override fun onLost(network: Network) {
                runCatching { connectivityManager.bindProcessToNetwork(null) }
            }
        }
        callback = networkCallback
        try {
            connectivityManager.requestNetwork(request, networkCallback, TIMEOUT_MS)
        } catch (se: SecurityException) {
            Log.w(TAG, "requestNetwork denied", se)
            callback = null
            mainHandler.post { onResult(false) }
        }
    }

    fun disconnect() {
        releaseRequest()
        runCatching { connectivityManager.bindProcessToNetwork(null) }
    }

    private fun releaseRequest() {
        callback?.let { cb -> runCatching { connectivityManager.unregisterNetworkCallback(cb) } }
        callback = null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildSpecifier(
        ssid: String,
        passphrase: String?,
        security: String?,
    ): WifiNetworkSpecifier = WifiNetworkSpecifier.Builder().apply {
        setSsid(ssid)
        if (!passphrase.isNullOrBlank()) {
            when (security) {
                "wpa3" -> setWpa3Passphrase(passphrase)
                else -> setWpa2Passphrase(passphrase)
            }
        }
    }.build()
}
