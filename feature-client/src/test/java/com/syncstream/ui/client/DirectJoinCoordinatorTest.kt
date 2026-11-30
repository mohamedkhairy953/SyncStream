package com.syncstream.ui.client

import com.syncstream.core.JoinInfo
import com.syncstream.signaling.ConnectionState
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectJoinCoordinatorTest {

    private val lanRoom = RoomTarget("192.168.1.42", 31415, "192.168.1.42")
    private val hotspotInfo = JoinInfo(
        host = "192.168.49.1",
        port = 31415,
        pin = "4827",
        wifiSsid = "DIRECT-SyncStream",
        wifiPassphrase = "12345678",
        wifiSecurity = "wpa2",
    )

    private class Harness(scope: TestScope) {
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
        var startDialCalls = 0
        var lastViaHotspot: Boolean? = null
        var stopDialCalls = 0
        var releaseHotspotCalls = 0

        val coordinator = DirectJoinCoordinator(
            scope = scope,
            connection = connection,
            startDial = { _, _, viaHotspot ->
                startDialCalls++
                lastViaHotspot = viaHotspot
                connection.value = ConnectionState.Connecting
            },
            stopDial = {
                stopDialCalls++
                connection.value = ConnectionState.Disconnected
            },
            releaseHotspot = {
                releaseHotspotCalls++
            },
        )
    }

    @Test
    fun directJoinTimesOutWhenUnreachableAndStopsDial() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(lanRoom, "1234")
        runCurrent()

        assertEquals(1, h.startDialCalls)
        assertTrue(h.coordinator.directJoin.value is DirectJoinState.Connecting)

        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS - 1)
        runCurrent()
        assertEquals(0, h.stopDialCalls)
        assertTrue(h.coordinator.directJoin.value is DirectJoinState.Connecting)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, h.stopDialCalls)
        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.LanUnreachable, failed.cause)
        assertTrue(failed.message.contains("192.168.1.42:31415"))
        assertTrue(failed.message.contains("AP isolation"))
    }

    @Test
    fun directJoinConnectionRefusedSurfacesRefusedDiagnostic() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(lanRoom, "1234")
        h.coordinator.recordDialError(ConnectException("Connection refused"))

        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS)
        runCurrent()

        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.LanUnreachable, failed.cause)
        assertTrue(failed.message.contains("refused the connection"))
    }

    @Test
    fun directJoinUnknownHostSurfacesHostNotFoundDiagnostic() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(RoomTarget("bad.local", 31415, "bad.local"), "1234")
        h.coordinator.recordDialError(UnknownHostException("bad.local"))

        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS)
        runCurrent()

        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.LanUnreachable, failed.cause)
        assertTrue(failed.message.contains("Couldn't find"))
    }

    @Test
    fun directJoinRejectedStopsImmediatelyWithSpecificCause() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(lanRoom, "0000")
        runCurrent()
        h.connection.value = ConnectionState.Rejected("bad pin")
        runCurrent()

        assertEquals(1, h.stopDialCalls)
        val wrong = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.WrongCode, wrong.cause)

        h.coordinator.startDirect(lanRoom, "1234")
        runCurrent()
        h.connection.value = ConnectionState.Rejected("session full")
        runCurrent()

        val full = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.RoomFull, full.cause)
    }

    @Test
    fun directJoinConnectedBeforeTimeoutDoesNotTimeoutOnMidSessionReconnect() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(lanRoom, "1234")
        runCurrent()

        advanceTimeBy(1_500)
        h.connection.value = ConnectionState.Connected("session-1")
        runCurrent()
        assertEquals(DirectJoinState.Connected, h.coordinator.directJoin.value)

        // Mid-session drop back to Connecting should not trigger initial-join timeout.
        h.connection.value = ConnectionState.Connecting
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(0, h.stopDialCalls)
        assertEquals(DirectJoinState.Connected, h.coordinator.directJoin.value)
    }

    @Test
    fun retryAfterTimeoutRedialsLastTargetAndSucceeds() = runTest {
        val h = Harness(this)
        h.coordinator.startDirect(lanRoom, "1234")
        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS)
        runCurrent()
        assertTrue(h.coordinator.directJoin.value is DirectJoinState.Failed)

        val retried = h.coordinator.retry(
            isSdkSupported = true,
            manualMessageProvider = { "" },
            connectWifi = { _, _ -> },
        )
        assertTrue(retried)
        assertEquals(2, h.startDialCalls)
        assertTrue(h.coordinator.directJoin.value is DirectJoinState.Connecting)

        h.connection.value = ConnectionState.Connected("session-2")
        runCurrent()
        assertEquals(DirectJoinState.Connected, h.coordinator.directJoin.value)
    }

    @Test
    fun hotspotJoinWaitsForWelcomeBeforeEmittingJoined() = runTest {
        val h = Harness(this)
        var wifiCallback: ((Boolean) -> Unit)? = null
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "manual",
        ) { cb -> wifiCallback = cb }

        assertEquals(HotspotJoinState.Connecting("DIRECT-SyncStream"), h.coordinator.hotspotJoin.value)
        assertEquals(
            DirectJoinState.Connecting.Stage.JoiningHotspotWifi,
            (h.coordinator.directJoin.value as DirectJoinState.Connecting).stage,
        )

        // Wi-Fi connects, but WebSocket has not welcomed us yet -> must NOT emit Joined yet.
        wifiCallback!!.invoke(true)
        runCurrent()
        assertEquals(1, h.startDialCalls)
        assertEquals(true, h.lastViaHotspot)
        assertEquals(HotspotJoinState.Connecting("DIRECT-SyncStream"), h.coordinator.hotspotJoin.value)
        assertEquals(
            DirectJoinState.Connecting.Stage.DialingRoom,
            (h.coordinator.directJoin.value as DirectJoinState.Connecting).stage,
        )

        // Now WebSocket Welcome arrives.
        h.connection.value = ConnectionState.Connected("hotspot-session")
        runCurrent()
        assertEquals(HotspotJoinState.Joined, h.coordinator.hotspotJoin.value)
        assertEquals(DirectJoinState.Connected, h.coordinator.directJoin.value)
    }

    @Test
    fun hotspotWifiFailureDoesNotDialAndSurfacesWifiCause() = runTest {
        val h = Harness(this)
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "Couldn't join the host's hotspot.",
        ) { cb -> cb(false) }

        assertEquals(0, h.startDialCalls)
        assertEquals(1, h.releaseHotspotCalls)
        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.HotspotWifiFailed, failed.cause)
        assertEquals(
            HotspotJoinState.Failed("Couldn't join the host's hotspot."),
            h.coordinator.hotspotJoin.value,
        )
    }

    @Test
    fun hotspotRoomTimeoutStopsDialReleasesHotspotAndReportsHotspotEndpoint() = runTest {
        val h = Harness(this)
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "manual",
        ) { cb -> cb(true) }

        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS)
        runCurrent()

        assertEquals(1, h.stopDialCalls)
        assertEquals(1, h.releaseHotspotCalls)
        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.HotspotRoomUnreachable, failed.cause)
        assertTrue(failed.message.contains("DIRECT-SyncStream"))
        assertTrue(failed.message.contains("192.168.49.1:31415"))
        assertEquals(HotspotJoinState.Failed(failed.message), h.coordinator.hotspotJoin.value)
    }

    @Test
    fun hotspotRoomRejectedStopsDialAndReleasesHotspot() = runTest {
        val h = Harness(this)
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "manual",
        ) { cb -> cb(true) }
        runCurrent()

        h.connection.value = ConnectionState.Rejected("bad pin")
        runCurrent()

        assertEquals(1, h.stopDialCalls)
        assertEquals(1, h.releaseHotspotCalls)
        val failed = h.coordinator.directJoin.value as DirectJoinState.Failed
        assertEquals(DirectJoinCause.WrongCode, failed.cause)
        assertTrue(failed.message.contains("DIRECT-SyncStream"))
    }

    @Test
    fun cancelHotspotWhileWaitingForWifiIgnoresLateCallback() = runTest {
        val h = Harness(this)
        var wifiCallback: ((Boolean) -> Unit)? = null
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "manual",
        ) { cb -> wifiCallback = cb }

        h.coordinator.cancelHotspot()
        assertEquals(HotspotJoinState.Idle, h.coordinator.hotspotJoin.value)
        assertEquals(DirectJoinState.Idle, h.coordinator.directJoin.value)
        assertEquals(1, h.releaseHotspotCalls)

        // Late onAvailable after user cancelled should not dial and must release the binding.
        wifiCallback!!.invoke(true)
        runCurrent()
        assertEquals(0, h.startDialCalls)
        assertEquals(2, h.releaseHotspotCalls)
        assertEquals(HotspotJoinState.Idle, h.coordinator.hotspotJoin.value)
    }

    @Test
    fun cancelHotspotWhileDialingRoomStopsDialAndReleasesHotspot() = runTest {
        val h = Harness(this)
        h.coordinator.startHotspot(
            info = hotspotInfo,
            isSdkSupported = true,
            manualMessage = "manual",
        ) { cb -> cb(true) }
        runCurrent()

        h.coordinator.cancelHotspot()
        assertEquals(1, h.stopDialCalls)
        assertEquals(1, h.releaseHotspotCalls)
        assertEquals(HotspotJoinState.Idle, h.coordinator.hotspotJoin.value)
        assertEquals(DirectJoinState.Idle, h.coordinator.directJoin.value)

        // Ensure no late timeout fires after cancellation.
        advanceTimeBy(INITIAL_JOIN_TIMEOUT_MS + 1_000)
        runCurrent()
        assertEquals(1, h.stopDialCalls)
        assertEquals(DirectJoinState.Idle, h.coordinator.directJoin.value)
    }
}
