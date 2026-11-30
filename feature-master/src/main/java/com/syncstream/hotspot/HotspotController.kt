package com.syncstream.hotspot

import android.content.Context
import android.location.LocationManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.concurrent.Executor

private const val TAG = "HotspotController"

/** Credentials of the local-only hotspot the master is sharing. */
data class HotspotInfo(
    val ssid: String,
    val passphrase: String?,
    /** "wpa2", "wpa3" or "open" — used by the guest's WifiNetworkSpecifier. */
    val security: String,
)

sealed interface HotspotState {
    data object Idle : HotspotState
    data object Starting : HotspotState
    data class Active(val info: HotspotInfo) : HotspotState
    data class Failed(val message: String) : HotspotState
}

/**
 * Owns the master's local-only Wi-Fi hotspot ([WifiManager.startLocalOnlyHotspot]).
 *
 * A local-only hotspot has no internet access by design: it exists so nearby guests can reach this
 * device's signaling server and WebRTC host candidates. The SSID/passphrase are published in
 * [state] so the invite sheet can show them and put them in the join QR.
 *
 * Where the framework exposes `SoftApConfiguration.Builder#setPassphrase` (Android 16.1+), the app
 * creates the hotspot with its own 8-digit numeric password. On older versions the system generates
 * the password instead; the API is checked at runtime, so this never crashes on older devices.
 *
 * Requires NEARBY_WIFI_DEVICES on API 33+ and ACCESS_FINE_LOCATION (with location services on) on
 * API 26–32. Those permissions are requested by the invite sheet; this class only surfaces a
 * readable failure if the platform rejects the request.
 */
class HotspotController(context: Context) {

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private val _state = MutableStateFlow<HotspotState>(HotspotState.Idle)
    val state: StateFlow<HotspotState> = _state.asStateFlow()

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var stopRequested = false

    private val callback = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
            if (stopRequested) {
                runCatching { reservation.close() }
                _state.value = HotspotState.Idle
                return
            }
            this@HotspotController.reservation = reservation
            val info = readInfo(reservation)
            if (info == null) {
                runCatching { reservation.close() }
                this@HotspotController.reservation = null
                _state.value = HotspotState.Failed("The hotspot started but its network details were unavailable.")
            } else {
                Log.i(TAG, "hotspot active ssid='${info.ssid}' security=${info.security}")
                _state.value = HotspotState.Active(info)
            }
        }

        override fun onStopped() {
            reservation = null
            _state.value = HotspotState.Idle
        }

        override fun onFailed(reason: Int) {
            reservation = null
            Log.w(TAG, "hotspot failed reason=$reason")
            _state.value = if (stopRequested) HotspotState.Idle else HotspotState.Failed(failureMessage(reason))
        }
    }

    /** Starts the hotspot. Idempotent while [HotspotState.Starting] or [HotspotState.Active]. */
    fun start() {
        val current = _state.value
        if (current is HotspotState.Starting || current is HotspotState.Active) return

        stopRequested = false
        if (!locationEnabled()) {
            _state.value = HotspotState.Failed("Turn on Location services to create a hotspot.")
            return
        }

        _state.value = HotspotState.Starting
        if (startWithNumericPassword()) return
        try {
            @Suppress("DEPRECATION") // LocalOnlyHotspot has no config parameter before API 36.
            wifiManager.startLocalOnlyHotspot(callback, mainHandler)
        } catch (se: SecurityException) {
            Log.w(TAG, "startLocalOnlyHotspot denied", se)
            _state.value = HotspotState.Failed(
                "Allow Nearby Wi-Fi devices to create a hotspot, then try again.",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "startLocalOnlyHotspot threw", t)
            _state.value = HotspotState.Failed(t.message ?: "Couldn't create a hotspot.")
        }
    }

    /**
     * Tries to create the hotspot with an app-chosen 8-digit numeric password. The passphrase
     * setter only exists on Android 16.1+ (it is absent from the base API 36 SDK), so it is
     * resolved at runtime; any failure falls back to the legacy system-generated password.
     */
    private fun startWithNumericPassword(): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return runCatching {
            val builderClass = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = builderClass.getDeclaredConstructor().newInstance()
            val setPassphrase = builderClass.getMethod(
                "setPassphrase",
                String::class.java,
                Int::class.javaPrimitiveType!!,
            )
            setPassphrase.invoke(
                builder,
                numericPassword(),
                SoftApConfiguration.SECURITY_TYPE_WPA2_PSK,
            )
            val config = builderClass.getMethod("build").invoke(builder) as SoftApConfiguration
            wifiManager.startLocalOnlyHotspotWithConfiguration(
                config,
                Executor { command -> mainHandler.post(command) },
                callback,
            )
            Log.i(TAG, "starting local-only hotspot with an 8-digit password")
            true
        }.getOrElse { t ->
            Log.i(TAG, "8-digit password API unavailable; using the system password", t)
            false
        }
    }

    private fun numericPassword(): String =
        (10_000_000 + random.nextInt(90_000_000)).toString()

    /** Stops the hotspot and releases the system reservation. Safe in any state. */
    fun stop() {
        stopRequested = true
        runCatching { reservation?.close() }
        reservation = null
        _state.value = HotspotState.Idle
    }

    private fun readInfo(reservation: WifiManager.LocalOnlyHotspotReservation): HotspotInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            readSoftApInfo(reservation.softApConfiguration)
        } else {
            @Suppress("DEPRECATION")
            readLegacyInfo(reservation.wifiConfiguration)
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readSoftApInfo(config: SoftApConfiguration?): HotspotInfo? {
        if (config == null) return null
        val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            config.wifiSsid?.bytes?.toString(Charsets.UTF_8)
        } else {
            @Suppress("DEPRECATION")
            config.ssid
        }?.takeIf { it.isNotBlank() } ?: return null
        val passphrase = config.passphrase?.takeIf { it.isNotBlank() }
        val security = when (config.securityType) {
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "wpa3"
            SoftApConfiguration.SECURITY_TYPE_OPEN,
            SoftApConfiguration.SECURITY_TYPE_WPA3_OWE,
            SoftApConfiguration.SECURITY_TYPE_WPA3_OWE_TRANSITION -> "open"
            // WPA2 and the WPA3 transition mode both accept a WPA2 passphrase.
            else -> "wpa2"
        }
        return HotspotInfo(ssid, passphrase, security)
    }

    @Suppress("DEPRECATION")
    private fun readLegacyInfo(config: android.net.wifi.WifiConfiguration?): HotspotInfo? {
        if (config == null) return null
        val ssid = config.SSID?.trim('"')?.takeIf { it.isNotBlank() } ?: return null
        val passphrase = config.preSharedKey?.trim('"')?.takeIf { it.isNotBlank() }
        return HotspotInfo(ssid, passphrase, if (passphrase == null) "open" else "wpa2")
    }

    private fun locationEnabled(): Boolean {
        // LocalOnlyHotspot is location-gated only on API 26–32 (targetSdk ≤ 32 uses
        // ACCESS_FINE_LOCATION). API 33+ uses NEARBY_WIFI_DEVICES instead.
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.P..Build.VERSION_CODES.S_V2) return true
        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return true
        return manager.isLocationEnabled
    }

    private fun failureMessage(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            "No Wi-Fi channel is available for a hotspot. Turn Wi-Fi off and on, then try again."
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "This device can't create a hotspot while it is on Wi-Fi. Turn off Wi-Fi, then try again."
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "Hotspot creation is disabled on this device."
        else ->
            "Couldn't create a hotspot. Try again."
    }
}
