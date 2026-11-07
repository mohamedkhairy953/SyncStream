package com.syncstream.sync

import android.os.SystemClock
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.DataChannel
import java.nio.ByteBuffer

/**
 * Drives the "cmd" (ordered, reliable) DataChannel command stream in both directions.
 *
 * MASTER: registers each client's cmd channel and broadcasts [SyncMessage.Play]/[SyncMessage.Pause]/
 * [SyncMessage.Seek]/[SyncMessage.End] plus a [SyncMessage.State] heartbeat (the service ticks every
 * 1 s). Every outbound position-bearing command stamps `masterClockMs = elapsedRealtime()`.
 * Also observes incoming client requests ([SyncMessage.PlayReq]/[PauseReq]/[SeekReq]) and
 * forwards them to [Callbacks].
 *
 * CLIENT: consumes the command stream and continuously recomputes the displayed playhead using the
 * latest authoritative [SyncMessage.State] plus [ClockSync.offsetMs]:
 *
 *   playhead = state.positionMs + (if playing) (clientNow + offset - state.masterClockMs)
 *
 * clamped to `[0, durationMs]`. The displayed value is recomputed on each incoming message; the UI
 * extrapolates between messages from this base (the formula is monotonic for a fixed State).
 * The client can also send playback requests ([sendPlayRequest], [sendPauseRequest],
 * [sendSeekRequest]) back to the master on the same channel.
 */
class SyncEngine(private val scope: CoroutineScope) {

    /** Callback for master-side handling of client playback requests. */
    interface Callbacks {
        fun onClientPlay(positionMs: Long)
        fun onClientPause(positionMs: Long)
        fun onClientSeek(positionMs: Long)
        fun onClientSpeed(speed: Float)

        /** A guest asked for 0-based PDF [page]; default no-op so timed-only masters ignore it. */
        fun onClientPage(page: Int) {}

        /** A guest asked for 0-based playlist [index]; default no-op. */
        fun onClientItem(index: Int) {}
    }

    private var masterCallbacks: Callbacks? = null

    /** Sets the master-side callback for client playback requests. */
    fun setMasterCallbacks(callbacks: Callbacks?) {
        masterCallbacks = callbacks
    }

    // ---- Master side ----

    /** Registered client cmd channels keyed by sessionId. */
    private val cmdChannels = ConcurrentHashMap<String, DataChannel>()

    /** Registers (or replaces) the cmd channel for [sessionId]. Observes incoming client requests. */
    fun registerCmdChannel(sessionId: String, channel: DataChannel) {
        cmdChannels[sessionId] = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val msg = decode(buffer.data) ?: return
                handleMasterMessage(sessionId, msg)
            }
        })
    }

    private fun handleMasterMessage(sessionId: String, message: SyncMessage) {
        when (message) {
            is SyncMessage.PlayReq -> masterCallbacks?.onClientPlay(message.positionMs)
            is SyncMessage.PauseReq -> masterCallbacks?.onClientPause(message.positionMs)
            is SyncMessage.SeekReq -> masterCallbacks?.onClientSeek(message.positionMs)
            is SyncMessage.SpeedReq -> masterCallbacks?.onClientSpeed(message.speed)
            is SyncMessage.PageReq -> masterCallbacks?.onClientPage(message.page)
            is SyncMessage.ItemReq -> masterCallbacks?.onClientItem(message.index)
            else -> Unit // master ignores its own broadcast types echoed back
        }
    }

    /** Unregisters the cmd channel for [sessionId] (peer gone / reconnect). */
    fun unregisterCmdChannel(sessionId: String) {
        cmdChannels.remove(sessionId)
    }

    fun broadcastPlay(positionMs: Long) {
        broadcast(SyncMessage.Play(positionMs = positionMs, masterClockMs = SystemClock.elapsedRealtime()))
    }

    fun broadcastPause(positionMs: Long) {
        broadcast(SyncMessage.Pause(positionMs = positionMs, masterClockMs = SystemClock.elapsedRealtime()))
    }

    fun broadcastSeek(positionMs: Long) {
        broadcast(SyncMessage.Seek(positionMs = positionMs, masterClockMs = SystemClock.elapsedRealtime()))
    }

    /** Heartbeat (caller ticks every 1 s). Carries the authoritative master playback snapshot. */
    fun broadcastState(
        playing: Boolean,
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1f,
        mediaKind: String = "video",
        mediaTitle: String? = null,
        mediaId: String? = null,
        mediaPage: Int = 0,
        mediaPageCount: Int = 0,
        mediaSize: Long = -1L,
        itemIndex: Int = 0,
        itemCount: Int = 1,
        playlistVersion: Int = 0,
        slideshow: Boolean = false,
    ) {
        broadcast(
            SyncMessage.State(
                playing = playing,
                positionMs = positionMs,
                masterClockMs = SystemClock.elapsedRealtime(),
                durationMs = durationMs,
                speed = speed,
                mediaKind = mediaKind,
                mediaTitle = mediaTitle,
                mediaId = mediaId,
                mediaPage = mediaPage,
                mediaPageCount = mediaPageCount,
                mediaSize = mediaSize,
                itemIndex = itemIndex,
                itemCount = itemCount,
                playlistVersion = playlistVersion,
                slideshow = slideshow,
            ),
        )
    }

    /** Flip every guest to 0-based PDF [page] now (the heartbeat repeats it for late joiners). */
    fun broadcastShowPage(page: Int) {
        broadcast(SyncMessage.ShowPage(page))
    }

    /** Switch every guest to 0-based playlist [index] now (the heartbeat repeats it for late joiners). */
    fun broadcastShowItem(index: Int) {
        broadcast(SyncMessage.ShowItem(index))
    }

    fun broadcastEnd() {
        broadcast(SyncMessage.End)
    }

    private fun broadcast(message: SyncMessage) {
        if (cmdChannels.isEmpty()) return
        val bytes = encode(message)
        cmdChannels.values.forEach { channel ->
            if (channel.state() == DataChannel.State.OPEN) {
                runCatching {
                    channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), /* binary = */ false))
                }
            }
        }
    }

    // ---- Client side ----

    private val _clientPlayhead = MutableStateFlow(
        PlayheadInfo(playing = false, positionMs = 0L, durationMs = 0L),
    )
    val clientPlayhead: StateFlow<PlayheadInfo> = _clientPlayhead.asStateFlow()

    private var clientChannel: DataChannel? = null
    private var clientObserver: DataChannel.Observer? = null
    private var clientClock: ClockSync? = null

    /** Latest authoritative state from the master, used as the extrapolation base. */
    @Volatile
    private var lastState: SyncMessage.State? = null

    @Volatile
    private var ended = false

    /**
     * CLIENT: attaches the cmd channel and the [clock] used for offset extrapolation. Begins folding
     * incoming commands into [clientPlayhead]. Replaces any prior attachment.
     */
    fun attachClientCmdChannel(channel: DataChannel, clock: ClockSync) {
        detachClient()
        clientChannel = channel
        clientClock = clock
        val obs = object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val msg = decode(buffer.data) ?: return
                handleClientMessage(msg)
            }
        }
        clientObserver = obs
        channel.registerObserver(obs)
    }

    /** CLIENT: detaches the cmd channel observer. */
    fun detachClient() {
        clientObserver?.let { clientChannel?.unregisterObserver() }
        clientObserver = null
        clientChannel = null
        clientClock = null
        lastState = null
        ended = false
    }

    /** CLIENT: request the master to play/resume at [positionMs]. */
    fun sendPlayRequest(positionMs: Long) {
        sendToMaster(SyncMessage.PlayReq(positionMs))
    }

    /** CLIENT: request the master to pause at [positionMs]. */
    fun sendPauseRequest(positionMs: Long) {
        sendToMaster(SyncMessage.PauseReq(positionMs))
    }

    /** CLIENT: request the master to seek to [positionMs]. */
    fun sendSeekRequest(positionMs: Long) {
        sendToMaster(SyncMessage.SeekReq(positionMs))
    }

    /** CLIENT: request the master to change playback speed. */
    fun sendSpeedRequest(speed: Float) {
        sendToMaster(SyncMessage.SpeedReq(speed))
    }

    /** CLIENT: request the master to show 0-based PDF [page] to everyone. */
    fun sendPageRequest(page: Int) {
        sendToMaster(SyncMessage.PageReq(page))
    }

    /** CLIENT: request the master to switch to 0-based playlist [index] for everyone. */
    fun sendItemRequest(index: Int) {
        sendToMaster(SyncMessage.ItemReq(index))
    }

    private fun sendToMaster(message: SyncMessage) {
        val channel = clientChannel ?: return
        if (channel.state() != DataChannel.State.OPEN) return
        val bytes = encode(message)
        runCatching {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), /* binary = */ false))
        }
    }

    private fun handleClientMessage(message: SyncMessage) {
        when (message) {
            is SyncMessage.State -> {
                ended = false
                lastState = message
                publishPlayhead(message)
            }
            is SyncMessage.Play -> {
                ended = false // replay / new video after End
                val base = synthesizeState(playing = true, positionMs = message.positionMs, masterClockMs = message.masterClockMs)
                publishPlayhead(base)
            }
            is SyncMessage.Pause -> {
                val base = synthesizeState(playing = false, positionMs = message.positionMs, masterClockMs = message.masterClockMs)
                publishPlayhead(base)
            }
            is SyncMessage.Seek -> {
                ended = false // loop restart / new video after End
                val prev = lastState
                val base = synthesizeState(
                    playing = prev?.playing ?: false,
                    positionMs = message.positionMs,
                    masterClockMs = message.masterClockMs,
                )
                publishPlayhead(base)
            }
            is SyncMessage.ShowPage -> {
                // Page flips never touch the clock: re-publish the last base with the new page.
                val prev = lastState ?: return
                val state = prev.copy(mediaPage = message.page)
                lastState = state
                publishPlayhead(state)
            }
            is SyncMessage.ShowItem -> {
                ended = false
                val prev = lastState ?: return
                val state = prev.copy(
                    playing = false,
                    positionMs = 0L,
                    mediaPage = 0,
                    itemIndex = message.index,
                )
                lastState = state
                publishPlayhead(state)
            }
            SyncMessage.End -> {
                ended = true
                val prev = lastState
                _clientPlayhead.value = PlayheadInfo(
                    playing = false,
                    positionMs = prev?.durationMs ?: _clientPlayhead.value.positionMs,
                    durationMs = prev?.durationMs ?: _clientPlayhead.value.durationMs,
                    mediaKind = prev?.mediaKind ?: "video",
                    mediaTitle = prev?.mediaTitle,
                    mediaId = prev?.mediaId,
                    mediaPage = prev?.mediaPage ?: 0,
                    mediaPageCount = prev?.mediaPageCount ?: 0,
                    mediaSize = prev?.mediaSize ?: -1L,
                    itemIndex = prev?.itemIndex ?: 0,
                    itemCount = prev?.itemCount ?: 1,
                    playlistVersion = prev?.playlistVersion ?: 0,
                    slideshow = prev?.slideshow ?: false,
                )
            }
            is SyncMessage.Ping, is SyncMessage.Pong,
            is SyncMessage.PlayReq, is SyncMessage.PauseReq, is SyncMessage.SeekReq,
            is SyncMessage.SpeedReq, is SyncMessage.PageReq, is SyncMessage.ItemReq,
            -> Unit // clock-channel traffic or master-bound requests; ignore on client
        }
    }

    /**
     * Builds a State base from a non-heartbeat command, preserving the last-known duration so the
     * playhead stays clamped correctly before the next heartbeat arrives.
     */
    private fun synthesizeState(playing: Boolean, positionMs: Long, masterClockMs: Long): SyncMessage.State {
        val prev = lastState
        val state = SyncMessage.State(
            playing = playing,
            positionMs = positionMs,
            masterClockMs = masterClockMs,
            durationMs = prev?.durationMs ?: 0L,
            mediaKind = prev?.mediaKind ?: "video",
            mediaTitle = prev?.mediaTitle,
            mediaId = prev?.mediaId,
            mediaPage = prev?.mediaPage ?: 0,
            mediaPageCount = prev?.mediaPageCount ?: 0,
            mediaSize = prev?.mediaSize ?: -1L,
            itemIndex = prev?.itemIndex ?: 0,
            itemCount = prev?.itemCount ?: 1,
            playlistVersion = prev?.playlistVersion ?: 0,
            slideshow = prev?.slideshow ?: false,
        )
        lastState = state
        return state
    }

    /**
     * Computes the displayed playhead from [state] and the current clock offset:
     * `positionMs + (if playing) speed * (clientNow + offset - state.masterClockMs)`, clamped to
     * the duration. The speed factor accounts for non-1x playback so the extrapolated position
     * advances at the correct rate relative to wall-clock time.
     */
    private fun publishPlayhead(state: SyncMessage.State) {
        if (ended) return
        val offset = clientClock?.offsetMs?.value ?: 0L
        val speed = state.speed.coerceAtLeast(0f)
        val extrapolated = if (state.playing) {
            val clientNow = SystemClock.elapsedRealtime()
            state.positionMs + ((clientNow + offset - state.masterClockMs) * speed).toLong()
        } else {
            state.positionMs
        }
        val duration = state.durationMs
        val clamped = if (duration > 0L) {
            extrapolated.coerceIn(0L, duration)
        } else {
            extrapolated.coerceAtLeast(0L)
        }
        _clientPlayhead.value = PlayheadInfo(
            playing = state.playing,
            positionMs = clamped,
            durationMs = duration,
            speed = speed,
            mediaKind = state.mediaKind,
            mediaTitle = state.mediaTitle,
            mediaId = state.mediaId,
            mediaPage = state.mediaPage,
            mediaPageCount = state.mediaPageCount,
            mediaSize = state.mediaSize,
            itemIndex = state.itemIndex,
            itemCount = state.itemCount,
            playlistVersion = state.playlistVersion,
            slideshow = state.slideshow,
        )
    }

    // ---- shared codec ----

    private fun encode(message: SyncMessage): ByteArray =
        SyncJson.encodeToString(SyncMessage.serializer(), message).toByteArray(StandardCharsets.UTF_8)

    private fun decode(data: ByteBuffer): SyncMessage? {
        return try {
            val bytes = ByteArray(data.remaining())
            data.get(bytes)
            SyncJson.decodeFromString(SyncMessage.serializer(), String(bytes, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Computed client-side display playhead. [positionMs] is already clamped to `[0, durationMs]`.
 * The `media*` fields mirror the master's [SyncMessage.State] so the guest UI can branch
 * (video surface, audio panel, image, paged PDF, downloadable file) and fetch the right payload.
 */
data class PlayheadInfo(
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float = 1f,
    val mediaKind: String = "video",
    val mediaTitle: String? = null,
    val mediaId: String? = null,
    val mediaPage: Int = 0,
    val mediaPageCount: Int = 0,
    val mediaSize: Long = -1L,
    val itemIndex: Int = 0,
    val itemCount: Int = 1,
    val playlistVersion: Int = 0,
    val slideshow: Boolean = false,
)
