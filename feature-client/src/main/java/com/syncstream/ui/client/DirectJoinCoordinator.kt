package com.syncstream.ui.client

import com.syncstream.core.JoinInfo
import com.syncstream.signaling.ConnectionState
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val INITIAL_JOIN_TIMEOUT_MS = 9_000L

/** Target parameters for a direct join (`joinDirect`, `joinWithHotspot`, or `host:port:pin`). */
data class DirectJoinTarget(
    val room: RoomTarget,
    val pin: String,
    val hotspotInfo: JoinInfo? = null,
)

/** Stage/cause of an initial direct-join failure before the first WebSocket `Welcome`. */
enum class DirectJoinCause {
    HotspotWifiFailed,
    HotspotRoomUnreachable,
    LanUnreachable,
    WrongCode,
    RoomFull,
}

/** Lifecycle of an initial direct join (QR, hotspot QR, or manual `host:port:pin`). */
sealed interface DirectJoinState {
    data object Idle : DirectJoinState

    data class Connecting(
        val target: DirectJoinTarget,
        val stage: Stage = Stage.DialingRoom,
    ) : DirectJoinState {
        enum class Stage {
            JoiningHotspotWifi,
            DialingRoom,
        }
    }

    data object Connected : DirectJoinState

    data class Failed(
        val target: DirectJoinTarget,
        val cause: DirectJoinCause,
        val title: String,
        val message: String,
    ) : DirectJoinState
}

/**
 * Coordinates the initial dial timeout and stage-specific failure states for direct joins
 * (`joinDirect` and `joinWithHotspot`). Once [ConnectionState.Connected] is observed on an
 * attempt, monitoring ends so mid-session reconnects continue uninterrupted.
 */
internal class DirectJoinCoordinator(
    private val scope: CoroutineScope,
    private val connection: StateFlow<ConnectionState>,
    private val startDial: (room: RoomTarget, pin: String, viaHotspot: Boolean) -> Unit,
    private val stopDial: () -> Unit,
    private val releaseHotspot: () -> Unit,
    private val initialTimeoutMs: Long = INITIAL_JOIN_TIMEOUT_MS,
) {

    private val _directJoin = MutableStateFlow<DirectJoinState>(DirectJoinState.Idle)
    val directJoin: StateFlow<DirectJoinState> = _directJoin.asStateFlow()

    private val _hotspotJoin = MutableStateFlow<HotspotJoinState>(HotspotJoinState.Idle)
    val hotspotJoin: StateFlow<HotspotJoinState> = _hotspotJoin.asStateFlow()

    @Volatile
    private var lastDirectTarget: DirectJoinTarget? = null

    @Volatile
    private var lastDialError: Throwable? = null

    private var attemptToken = 0L
    private var monitorJob: Job? = null

    fun recordDialError(t: Throwable) {
        lastDialError = t
    }

    fun startDirect(room: RoomTarget, pin: String) {
        val token = ++attemptToken
        monitorJob?.cancel()
        monitorJob = null
        lastDialError = null
        val target = DirectJoinTarget(room = room, pin = pin, hotspotInfo = null)
        lastDirectTarget = target
        _hotspotJoin.value = HotspotJoinState.Idle
        _directJoin.value = DirectJoinState.Connecting(target, DirectJoinState.Connecting.Stage.DialingRoom)
        startDial(room, pin, false)
        launchInitialMonitor(token, target, isHotspot = false)
    }

    fun startHotspot(
        info: JoinInfo,
        isSdkSupported: Boolean,
        manualMessage: String,
        connectWifi: (onResult: (Boolean) -> Unit) -> Unit,
    ) {
        val token = ++attemptToken
        monitorJob?.cancel()
        monitorJob = null
        lastDialError = null

        val room = RoomTarget(info.host, info.port, info.host, info.fingerprint)
        val target = DirectJoinTarget(room = room, pin = info.pin, hotspotInfo = info)
        lastDirectTarget = target

        val ssid = info.wifiSsid?.takeIf { it.isNotBlank() }
        if (ssid == null) {
            val msg = "This room's QR code has no hotspot details."
            _hotspotJoin.value = HotspotJoinState.Failed(msg)
            _directJoin.value = DirectJoinState.Failed(
                target = target,
                cause = DirectJoinCause.HotspotWifiFailed,
                title = "Couldn't auto-connect",
                message = msg,
            )
            return
        }
        if (!isSdkSupported) {
            _hotspotJoin.value = HotspotJoinState.Failed(manualMessage)
            _directJoin.value = DirectJoinState.Failed(
                target = target,
                cause = DirectJoinCause.HotspotWifiFailed,
                title = "Connect manually",
                message = manualMessage,
            )
            return
        }

        _hotspotJoin.value = HotspotJoinState.Connecting(ssid)
        _directJoin.value = DirectJoinState.Connecting(
            target = target,
            stage = DirectJoinState.Connecting.Stage.JoiningHotspotWifi,
        )

        connectWifi { wifiConnected ->
            if (token != attemptToken) {
                if (wifiConnected) releaseHotspot()
                return@connectWifi
            }
            if (!wifiConnected) {
                releaseHotspot()
                _hotspotJoin.value = HotspotJoinState.Failed(manualMessage)
                _directJoin.value = DirectJoinState.Failed(
                    target = target,
                    cause = DirectJoinCause.HotspotWifiFailed,
                    title = "Couldn't auto-connect",
                    message = manualMessage,
                )
                return@connectWifi
            }

            _directJoin.value = DirectJoinState.Connecting(
                target = target,
                stage = DirectJoinState.Connecting.Stage.DialingRoom,
            )
            startDial(room, info.pin, true)
            launchInitialMonitor(token, target, isHotspot = true)
        }
    }

    fun retry(
        isSdkSupported: Boolean,
        manualMessageProvider: (JoinInfo) -> String,
        connectWifi: (JoinInfo, onResult: (Boolean) -> Unit) -> Unit,
    ): Boolean {
        val target = lastDirectTarget ?: return false
        val info = target.hotspotInfo
        if (info != null) {
            startHotspot(info, isSdkSupported, manualMessageProvider(info)) { cb -> connectWifi(info, cb) }
        } else {
            startDirect(target.room, target.pin)
        }
        return true
    }

    fun clearHotspotJoin() {
        _hotspotJoin.value = HotspotJoinState.Idle
    }

    fun cancelHotspot() {
        ++attemptToken
        monitorJob?.cancel()
        monitorJob = null
        lastDialError = null
        if (_directJoin.value !is DirectJoinState.Connected) {
            stopDial()
            _directJoin.value = DirectJoinState.Idle
        }
        releaseHotspot()
        _hotspotJoin.value = HotspotJoinState.Idle
    }

    fun onBeforeCodeJoin() {
        ++attemptToken
        monitorJob?.cancel()
        monitorJob = null
        lastDialError = null
        _directJoin.value = DirectJoinState.Idle
        _hotspotJoin.value = HotspotJoinState.Idle
    }

    fun onDisconnect() {
        ++attemptToken
        monitorJob?.cancel()
        monitorJob = null
        lastDialError = null
        _directJoin.value = DirectJoinState.Idle
        _hotspotJoin.value = HotspotJoinState.Idle
    }

    private fun launchInitialMonitor(
        token: Long,
        target: DirectJoinTarget,
        isHotspot: Boolean,
    ) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            val outcome = withTimeoutOrNull(initialTimeoutMs) {
                connection.first { it is ConnectionState.Connected || it is ConnectionState.Rejected }
            }
            if (token != attemptToken) return@launch
            when (outcome) {
                is ConnectionState.Connected -> {
                    _directJoin.value = DirectJoinState.Connected
                    if (isHotspot) {
                        _hotspotJoin.value = HotspotJoinState.Joined
                    }
                }
                is ConnectionState.Rejected -> {
                    stopDial()
                    if (isHotspot) releaseHotspot()
                    val failure = buildRejectionFailure(target, outcome.reason)
                    _directJoin.value = failure
                    if (isHotspot) {
                        _hotspotJoin.value = HotspotJoinState.Failed(failure.message)
                    }
                }
                null -> {
                    stopDial()
                    if (isHotspot) releaseHotspot()
                    val failure = buildTimeoutFailure(target, isHotspot, lastDialError, initialTimeoutMs)
                    _directJoin.value = failure
                    if (isHotspot) {
                        _hotspotJoin.value = HotspotJoinState.Failed(failure.message)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun buildRejectionFailure(target: DirectJoinTarget, reason: String?): DirectJoinState.Failed {
        val label = target.room.label
        val ssid = target.hotspotInfo?.wifiSsid
        return when (RoomCodeMatcher.classifyRejection(reason)) {
            AttemptResult.WrongCode -> DirectJoinState.Failed(
                target = target,
                cause = DirectJoinCause.WrongCode,
                title = "Couldn't join $label",
                message = if (!ssid.isNullOrBlank()) {
                    "Connected to hotspot \"$ssid\", but the room code was wrong."
                } else {
                    "The room code was wrong."
                },
            )
            else -> DirectJoinState.Failed(
                target = target,
                cause = DirectJoinCause.RoomFull,
                title = "Couldn't join $label",
                message = if (!ssid.isNullOrBlank()) {
                    "Connected to hotspot \"$ssid\", but that room is full (4 guests)."
                } else {
                    "That room is full (4 guests)."
                },
            )
        }
    }

    private fun buildTimeoutFailure(
        target: DirectJoinTarget,
        isHotspot: Boolean,
        lastError: Throwable?,
        timeoutMs: Long,
    ): DirectJoinState.Failed {
        val room = target.room
        val timeoutSec = (timeoutMs / 1000L).coerceAtLeast(1L)
        if (isHotspot) {
            val ssid = target.hotspotInfo?.wifiSsid ?: "the host's hotspot"
            return DirectJoinState.Failed(
                target = target,
                cause = DirectJoinCause.HotspotRoomUnreachable,
                title = "Couldn't reach room",
                message = "Connected to hotspot \"$ssid\", but couldn't reach the room at " +
                    "${room.host}:${room.port}. Make sure the host's room is still open.",
            )
        }
        val refused = findCause<ConnectException>(lastError)?.message?.contains("refused", ignoreCase = true) == true
        val unresolved = findCause<UnknownHostException>(lastError) != null ||
            findCause<UnresolvedAddressException>(lastError) != null
        val message = when {
            refused ->
                "${room.host}:${room.port} refused the connection. Make sure the host's room is still open and the address is right."
            unresolved ->
                "Couldn't find \"${room.host}\". Check the address and make sure both devices are on the same Wi-Fi."
            else ->
                "No response from ${room.host}:${room.port} after ${timeoutSec}s. Check that both devices are on the same Wi-Fi (no router AP isolation) and the room is open."
        }
        return DirectJoinState.Failed(
            target = target,
            cause = DirectJoinCause.LanUnreachable,
            title = "Couldn't reach ${room.label}",
            message = message,
        )
    }

    private inline fun <reified T : Throwable> findCause(t: Throwable?): T? {
        var cur = t
        var depth = 0
        while (cur != null && depth < 16) {
            if (cur is T) return cur
            cur = cur.cause
            depth++
        }
        return null
    }
}
