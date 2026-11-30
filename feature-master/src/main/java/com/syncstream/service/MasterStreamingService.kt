package com.syncstream.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.syncstream.appContainer
import com.syncstream.discovery.AdvertiseState
import com.syncstream.discovery.NsdAdvertiser
import com.syncstream.hotspot.HotspotController
import com.syncstream.hotspot.HotspotState
import com.syncstream.player.MasterPlayerController
import com.syncstream.player.PcmTapProcessor
import com.syncstream.player.PlaybackInfo
import com.syncstream.webrtc.ExoSurfaceVideoSource
import com.syncstream.signaling.ClientHandle
import com.syncstream.signaling.ClientRegistry
import com.syncstream.core.PeerState
import com.syncstream.core.SharedItem
import com.syncstream.signaling.HostCertificates
import com.syncstream.signaling.HostTlsConfig
import com.syncstream.signaling.MediaPayload
import com.syncstream.signaling.SignalingServer
import com.syncstream.sync.AudioStreamer
import com.syncstream.sync.ClockSync
import com.syncstream.sync.SyncEngine
import com.syncstream.webrtc.MasterPeerManager
import com.syncstream.webrtc.WebRtcCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.net.Inet4Address
import java.net.NetworkInterface
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import java.security.SecureRandom

/**
 * Foreground service (type mediaPlayback) that owns ALL master runtime state: NSD advertising,
 * the Ktor signaling server, the WebRTC peer fan-out, the ExoPlayer + MediaSession, clock sync,
 * the sync engine, and PCM audio streaming. The Activity binds via [LocalBinder] and only
 * observes the exposed [StateFlow]s — it never reaches into any core object.
 *
 * A media3 [androidx.media3.session.MediaSession] is attached to the ExoPlayer to legitimize the
 * FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK type. PARTIAL_WAKE_LOCK + a WifiLock are held for the
 * streaming duration. Teardown happens in strict reverse order in [onDestroy] / [stopStreaming].
 */
class MasterStreamingService : LifecycleService() {

    /** Binder handing the Activity an observe-only reference to this service. */
    inner class LocalBinder : Binder() {
        fun service(): MasterStreamingService = this@MasterStreamingService
    }

    private val binder = LocalBinder()

    // ---- App-scoped primitives (never released here) ----
    private val container by lazy { applicationContext.appContainer }

    /**
     * Service-scoped supervisor; cancelled on teardown. A CHILD of the app scope's job: the job is
     * added last so it overrides the app scope's own job (which would otherwise make
     * `serviceScope.cancel()` in [onDestroy] cancel the whole app scope).
     */
    private val serviceScope: CoroutineScope by lazy {
        val app = container.appScope.coroutineContext
        CoroutineScope(app + SupervisorJob(app[Job]))
    }

    /** ExoPlayer may only be touched on the main thread (it was built there). */
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- Core objects, created on startStreaming ----
    private var webRtcCore: WebRtcCore? = null
    private var videoSource: ExoSurfaceVideoSource? = null
    private var playerController: MasterPlayerController? = null
    private var pcmTap: PcmTapProcessor? = null
    private var signalingServer: SignalingServer? = null
    private var advertiser: NsdAdvertiser? = null
    private var hostTls: HostTlsConfig? = null
    private var peerManager: MasterPeerManager? = null
    private var syncEngine: SyncEngine? = null
    private var audioStreamer: AudioStreamer? = null
    private var hotspotController: HotspotController? = null
    private var hotspotJob: Job? = null
    private var boundPort: Int = 0
    private val registry = ClientRegistry(maxClients = MAX_CLIENTS)

    /** Per-client master-side clock responders keyed by sessionId. */
    private val masterClocks = mutableMapOf<String, ClockSync>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var heartbeatJob: Job? = null

    /** Playback + advertise observers of the current session; cancelled in [stopStreaming]. */
    private var observeJob: Job? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    private var started = false

    // ---- Observable state for MasterScreen ----
    private val _pin = MutableStateFlow("")
    val pin: StateFlow<String> = _pin.asStateFlow()

    private val _sessionLabel = MutableStateFlow("")
    val sessionLabel: StateFlow<String> = _sessionLabel.asStateFlow()

    val clients: StateFlow<List<ClientHandle>> get() = registry.clients

    private val _playback = MutableStateFlow(PlaybackInfo(playing = false, positionMs = 0, durationMs = 0, ended = false))
    val playback: StateFlow<PlaybackInfo> = _playback.asStateFlow()

    private val _advertise = MutableStateFlow<AdvertiseState>(AdvertiseState.Idle)
    val advertise: StateFlow<AdvertiseState> = _advertise.asStateFlow()

    /** "ip:port" of the signaling server for manual connect, or null while not hosting. */
    private val _endpoint = MutableStateFlow<String?>(null)
    val endpoint: StateFlow<String?> = _endpoint.asStateFlow()

    /**
     * SHA-256 fingerprint of the master's TLS certificate while hosting (null otherwise). It is
     * embedded in the join QR and the NSD TXT record so guests can pin the WSS/HTTPS identity.
     */
    private val _fingerprint = MutableStateFlow<String?>(null)
    val fingerprint: StateFlow<String?> = _fingerprint.asStateFlow()

    /** The optional local-only hotspot this master is sharing with guests. */
    private val _hotspot = MutableStateFlow<HotspotState>(HotspotState.Idle)
    val hotspot: StateFlow<HotspotState> = _hotspot.asStateFlow()

    private val _thermalWarning = MutableStateFlow(false)
    val thermalWarning: StateFlow<Boolean> = _thermalWarning.asStateFlow()

    private val _notificationsDenied = MutableStateFlow(false)
    val notificationsDenied: StateFlow<Boolean> = _notificationsDenied.asStateFlow()

    /** Exposes the shared EglBase context for UI renderers and the preview sink wiring. */
    fun eglContextProvider() = webRtcCore?.eglBase
    fun videoSourceProvider(): ExoSurfaceVideoSource? = videoSource

    private var pendingUri: Uri? = null
    private var pendingKind: String = "video"
    private var pendingTitle: String? = null
    private var pendingId: String? = null
    private var pendingSize: Long = -1L

    /** Current 0-based page of a PDF presentation (0 otherwise); mirrored to guests. */
    private val _mediaPage = MutableStateFlow(0)
    val mediaPage: StateFlow<Int> = _mediaPage.asStateFlow()

    /** Page count of a PDF presentation (0 for everything else). */
    private val _mediaPageCount = MutableStateFlow(0)
    val mediaPageCount: StateFlow<Int> = _mediaPageCount.asStateFlow()

    /** Current playlist of shared items (1..50). */
    private val _playlist = MutableStateFlow<List<SharedItem>>(emptyList())
    val playlist: StateFlow<List<SharedItem>> = _playlist.asStateFlow()

    private val playlistUris = mutableListOf<Uri>()
    private val playlistPayloads = mutableListOf<MediaPayload>()
    private var playlistVersion: Int = 0

    /** Current 0-based active index in [playlist]. */
    private val _itemIndex = MutableStateFlow(0)
    val itemIndex: StateFlow<Int> = _itemIndex.asStateFlow()

    /** Whether reaching the end of the playlist wraps back to item 0. */
    private val _loopPlaylist = MutableStateFlow(false)
    val loopPlaylist: StateFlow<Boolean> = _loopPlaylist.asStateFlow()

    /** Whether the photo slideshow timer is currently running. */
    private val _slideshow = MutableStateFlow(false)
    val slideshow: StateFlow<Boolean> = _slideshow.asStateFlow()

    private var slideshowIntervalMs: Long = DEFAULT_SLIDESHOW_MS
    private var slideshowJob: Job? = null

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> {
                @Suppress("DEPRECATION")
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_MEDIA_URI, Uri::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_MEDIA_URI)
                }
                if (uri != null) pendingUri = uri
                startStreaming()
            }
            ACTION_STOP -> {
                stopStreaming()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ---- Commands from UI ----

    /**
     * Loads a single-item playlist for [uri] paused at 0 (see [setPlaylist]).
     */
    fun setMediaUri(uri: Uri, kind: String = "video", title: String? = null) {
        setPlaylist(listOf(uri), listOf(kind), listOf(title))
    }

    /**
     * Replaces the current playlist with up to [MAX_PLAYLIST_ITEMS] [uris]; `kinds[i]` is the
     * presentation kind of `uris[i]` (items may mix kinds; a missing entry defaults to "video").
     * Registers all their payloads on [SignalingServer] so guests can prefetch upcoming items, and
     * shows item 0 paused at position 0 / page 0.
     */
    fun setPlaylist(uris: List<Uri>, kinds: List<String>, titles: List<String?> = emptyList()) {
        val capped = uris.take(MAX_PLAYLIST_ITEMS)
        if (capped.isEmpty()) return
        stopSlideshow()
        playlistUris.clear()
        playlistPayloads.clear()
        val items = mutableListOf<SharedItem>()
        capped.forEachIndexed { idx, uri ->
            val id = "${uri.toString().hashCode().toUInt().toString(16)}_$idx"
            val title = titles.getOrNull(idx)
            val kind = kinds.getOrNull(idx) ?: "video"
            val payload = buildMediaPayload(uri, id, title, kind)
            playlistUris += uri
            playlistPayloads += payload
            items += SharedItem(id = id, kind = kind, title = payload.name, size = payload.sizeBytes)
        }
        playlistVersion++
        _playlist.value = items
        signalingServer?.let { srv ->
            srv.clearMedia()
            playlistPayloads.forEach { srv.registerMedia(it) }
            srv.currentPlaylist = items
        }
        showItemInternal(0, autoPlay = false, stopSlideshowOnSwitch = false)
    }

    /**
     * Switches the room to 0-based playlist [index]. Resets page to 0 and position to 0 (paused
     * unless [autoPlay] is true, e.g. on M5b auto-advance). Manual navigation stops an active
     * photo slideshow.
     */
    fun showItem(index: Int, autoPlay: Boolean = false) {
        showItemInternal(index, autoPlay = autoPlay, stopSlideshowOnSwitch = true)
    }

    private fun showItemInternal(index: Int, autoPlay: Boolean, stopSlideshowOnSwitch: Boolean) {
        val items = _playlist.value
        if (items.isEmpty()) return
        val clamped = index.coerceIn(0, items.lastIndex)
        if (stopSlideshowOnSwitch) stopSlideshow()
        _itemIndex.value = clamped
        val uri = playlistUris[clamped]
        val item = items[clamped]
        val payload = playlistPayloads[clamped]
        pendingUri = uri
        pendingKind = item.kind
        pendingTitle = item.title
        pendingId = item.id
        pendingSize = item.size
        _mediaPage.value = 0
        _mediaPageCount.value = if (item.kind == "pdf") countPdfPages(uri) else 0
        signalingServer?.currentMedia = payload
        if (!started) {
            startStreaming()
            return
        }
        val pc = playerController ?: return
        pc.setMediaUri(uri, item.kind)
        syncEngine?.broadcastShowItem(clamped)
        syncEngine?.broadcastSeek(0L)
        if (autoPlay && (item.kind == "video" || item.kind == "audio")) {
            pc.play()
        }
        broadcastSnapshot(pc.playback.value)
    }

    /**
     * Shows 0-based [page] of the current PDF to the host and every guest (clamped to the page
     * count; no-op for other kinds). Guests get an immediate ShowPage; the heartbeat repeats it.
     */
    fun showPage(page: Int) {
        val count = _mediaPageCount.value
        if (pendingKind != "pdf" || count <= 0) return
        val clamped = page.coerceIn(0, count - 1)
        if (clamped == _mediaPage.value) return
        _mediaPage.value = clamped
        syncEngine?.broadcastShowPage(clamped)
    }

    /** Broadcasts a State heartbeat for [info] plus the current presentation metadata. */
    private fun broadcastSnapshot(info: PlaybackInfo, speed: Float = info.speed) {
        val items = _playlist.value
        syncEngine?.broadcastState(
            playing = info.playing,
            positionMs = info.positionMs,
            durationMs = info.durationMs,
            speed = speed,
            mediaKind = pendingKind.ifEmpty { info.kind },
            mediaTitle = pendingTitle,
            mediaId = pendingId,
            mediaPage = _mediaPage.value,
            mediaPageCount = _mediaPageCount.value,
            mediaSize = pendingSize,
            itemIndex = _itemIndex.value,
            itemCount = items.size.coerceAtLeast(1),
            playlistVersion = playlistVersion,
            slideshow = _slideshow.value,
        )
    }

    /** Page count of the PDF at [uri] via [PdfRenderer]; 0 when it can't be opened. */
    private fun countPdfPages(uri: Uri): Int = runCatching {
        applicationContext.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { it.pageCount }
        } ?: 0
    }.getOrDefault(0)

    private fun buildMediaPayload(uri: Uri, id: String, title: String?, kind: String): MediaPayload {
        val resolver = applicationContext.contentResolver
        val defaultMime = when (kind) {
            "image" -> "image/*"
            "pdf" -> "application/pdf"
            "audio" -> "audio/*"
            "video" -> "video/*"
            else -> "application/octet-stream"
        }
        val mime = runCatching { resolver.getType(uri) }.getOrNull() ?: defaultMime
        val size = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
        val safeName = title ?: uri.lastPathSegment ?: id
        return MediaPayload(
            id = id,
            name = safeName,
            mimeType = mime,
            sizeBytes = size,
            openStream = { runCatching { resolver.openInputStream(uri) }.getOrNull() },
        )
    }

    /**
     * Brings the service to the foreground, composes the runtime in dependency order, registers
     * NSD, starts Ktor, and acquires the wake/wifi locks. Idempotent: once live it does nothing
     * (in particular it does NOT reload the media; [setMediaUri] does that exactly once).
     */
    fun startStreaming() {
        if (started) return
        started = true

        // Foreground notification first (FGS requirement). POST_NOTIFICATIONS denial only affects
        // visibility on API 33+, not the ability to run; surface it for the in-app banner.
        ensureNotificationChannel()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                },
            )
        } catch (t: Throwable) {
            // SecurityException on missing notification permission etc.: keep running headless.
            _notificationsDenied.value = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            _notificationsDenied.value = !granted
        }

        // 4-digit PIN + label.
        _pin.value = generatePin()
        _sessionLabel.value = buildSessionLabel()

        acquireLocks()

        // Creation order (per plan): WebRtcCore -> ExoSurfaceVideoSource -> MasterPlayerController
        // -> SignalingServer -> NsdAdvertiser -> SyncEngine -> MasterPeerManager.
        val core = WebRtcCore(container.peerConnectionFactory, container.eglBase)
        webRtcCore = core

        val vs = ExoSurfaceVideoSource(core)
        videoSource = vs

        val tap = PcmTapProcessor()
        pcmTap = tap

        val player = MasterPlayerController(this, vs, tap)
        playerController = player
        // A loop restart (STATE_ENDED -> seek to 0, keep playing) must move the guests too.
        player.setOnLoop { syncEngine?.broadcastSeek(0L) }

        val audio = AudioStreamer()
        audioStreamer = audio
        tap.setOnChunk { pcm, masterClockMs -> audio.onPcmChunk(pcm, masterClockMs) }

        val sync = SyncEngine(serviceScope)
        syncEngine = sync
        // Guest requests arrive on the WebRTC signaling thread; ExoPlayer throws if touched off
        // the main thread, so hop there before acting on them.
        sync.setMasterCallbacks(object : SyncEngine.Callbacks {
            override fun onClientPlay(positionMs: Long) {
                mainHandler.post { play() }
            }

            override fun onClientPause(positionMs: Long) {
                mainHandler.post { pause() }
            }

            override fun onClientSeek(positionMs: Long) {
                mainHandler.post { seekTo(positionMs) }
            }

            override fun onClientSpeed(speed: Float) {
                mainHandler.post { setSpeed(speed) }
            }

            override fun onClientPage(page: Int) {
                mainHandler.post { showPage(page) }
            }

            override fun onClientItem(index: Int) {
                mainHandler.post { showItem(index) }
            }
        })

        val peers = MasterPeerManager(
            core = core,
            sharedTrack = vs.videoTrack,
            callbacks = peerCallbacks,
            scope = serviceScope,
        )
        peerManager = peers

        // The host's TLS identity: a self-signed certificate persisted in the app-private
        // keystore, created on first hosting and reused for every later session. The QR and the
        // NSD TXT record publish its fingerprint; guests refuse any other certificate.
        val tls = HostCertificates.getOrCreate(
            storeFile = File(applicationContext.filesDir, "syncstream-host.p12"),
            passwordFile = File(applicationContext.filesDir, "syncstream-host.pwd"),
        )
        hostTls = tls
        _fingerprint.value = tls.fingerprintHex

        val server = SignalingServer(
            pin = _pin.value,
            masterName = masterName(),
            tls = tls,
            registry = registry,
            callbacks = signalingCallbacks,
            scope = serviceScope,
        )
        signalingServer = server
        val port = server.start(SIGNALING_PORT)
        boundPort = port
        _endpoint.value = localEndpoint(port, preferAp = false)

        val nsd = NsdAdvertiser(applicationContext)
        advertiser = nsd
        nsd.register(port, _sessionLabel.value, tls.fingerprintHex)

        // Optional master-hosted hotspot. Guests on a different network can ask the host to
        // create one; the host's endpoint is then the SoftAP address and the join QR carries the
        // generated Wi-Fi credentials. The controller is owned here so it lives exactly as long
        // as the room.
        val hotspot = HotspotController(applicationContext)
        hotspotController = hotspot
        hotspotJob = serviceScope.launch {
            var wasSharing = false
            hotspot.state.collect { state ->
                _hotspot.value = state
                val sharing = state is HotspotState.Active
                if (sharing != wasSharing) {
                    wasSharing = sharing
                    refreshEndpointAndAdvertising()
                    if (sharing) {
                        // The SoftAP interface can appear a moment after the reservation is
                        // granted; re-read the address once it is up so the QR never points at
                        // the Wi-Fi station address.
                        delay(1_200)
                        if (started && _hotspot.value is HotspotState.Active) {
                            _endpoint.value = localEndpoint(boundPort, preferAp = true)
                        }
                    }
                }
            }
        }

        registerThermalListener()
        observePlayback()

        if (playlistPayloads.isNotEmpty()) {
            playlistPayloads.forEach { server.registerMedia(it) }
            server.currentPlaylist = _playlist.value
            val activeIdx = _itemIndex.value.coerceIn(0, playlistPayloads.lastIndex)
            server.currentMedia = playlistPayloads[activeIdx]
            player.setMediaUri(playlistUris[activeIdx], pendingKind)
        } else {
            pendingUri?.let { u ->
                val id = pendingId ?: u.toString().hashCode().toUInt().toString(16).also { pendingId = it }
                val payload = buildMediaPayload(u, id, pendingTitle, pendingKind)
                pendingSize = payload.sizeBytes
                server.currentMedia = payload
                player.setMediaUri(u, pendingKind)
            }
        }

        // 1s State heartbeat broadcast to all clients.
        // Runs on main: ExoPlayer may only be touched there, and broadcasting from the same thread
        // as the playback observer keeps State ordered with Play/Pause/Seek.
        heartbeatJob = serviceScope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                delay(HEARTBEAT_MS)
                val pc = playerController ?: continue
                // Re-sample the live state (this also refreshes [playback] for the host UI, so it
                // can never stay stale for more than a tick), then broadcast it.
                pc.refresh()
                broadcastSnapshot(pc.playback.value)
            }
        }
    }

    // play()/pause() only drive the player. The resulting transition, like every other one
    // (audio focus, becoming-noisy, media buttons, end), reaches the UI through
    // [MasterPlayerController.playback] and is broadcast to guests by [observePlayback].
    fun play() {
        playerController?.play()
    }

    fun pause() {
        stopSlideshow()
        playerController?.pause()
    }

    fun seekTo(positionMs: Long) {
        playerController?.seekTo(positionMs)
        syncEngine?.broadcastSeek(positionMs)
    }

    fun setLoop(enabled: Boolean) {
        playerController?.setLoop(enabled)
    }

    fun setLoopPlaylist(enabled: Boolean) {
        _loopPlaylist.value = enabled
    }

    /**
     * Starts or stops the master-side photo slideshow timer (M5c). Advances `showItem(index + 1)`
     * every [intervalMs] while the active item is a photo; stops automatically on manual item
     * navigation, on landing on a non-photo item of a mixed playlist, or on reaching the end (when
     * [loopPlaylist] is false).
     */
    fun setSlideshow(enabled: Boolean, intervalMs: Long = DEFAULT_SLIDESHOW_MS) {
        slideshowIntervalMs = intervalMs
        if (!enabled || pendingKind != "image" || _playlist.value.size <= 1) {
            stopSlideshow()
            playerController?.let { broadcastSnapshot(it.playback.value) }
            return
        }
        if (_slideshow.value) return
        _slideshow.value = true
        playerController?.let { broadcastSnapshot(it.playback.value) }
        slideshowJob?.cancel()
        slideshowJob = serviceScope.launch(Dispatchers.Main.immediate) {
            while (isActive && _slideshow.value) {
                delay(slideshowIntervalMs)
                if (!_slideshow.value || pendingKind != "image") break
                val items = _playlist.value
                val next = _itemIndex.value + 1
                if (next < items.size) {
                    showItemInternal(next, autoPlay = false, stopSlideshowOnSwitch = false)
                } else if (_loopPlaylist.value && items.isNotEmpty()) {
                    showItemInternal(0, autoPlay = false, stopSlideshowOnSwitch = false)
                } else {
                    stopSlideshow()
                    playerController?.let { broadcastSnapshot(it.playback.value) }
                    break
                }
                // Mixed playlist: the slideshow only runs across photos. Landing on a video, song,
                // PDF or file ends it there (that item stays shown until someone navigates).
                if (pendingKind != "image") {
                    stopSlideshow()
                    playerController?.let { broadcastSnapshot(it.playback.value) }
                    break
                }
            }
        }
    }

    private fun stopSlideshow() {
        slideshowJob?.cancel()
        slideshowJob = null
        _slideshow.value = false
    }

    fun setSpeed(speed: Float) {
        val pc = playerController ?: return
        pc.setSpeed(speed)
        broadcastSnapshot(pc.playback.value, speed = speed)
    }

    /** Starts the optional local-only hotspot (the invite sheet requests the permission first). */
    fun startHotspot() {
        hotspotController?.start()
    }

    /** Stops sharing the local-only hotspot and falls back to the regular LAN endpoint. */
    fun stopHotspot() {
        hotspotController?.stop()
    }

    /** Tears down all runtime in strict reverse order. App-scoped EGL/factory persist. */
    fun stopStreaming() {
        if (!started) return
        started = false

        hotspotJob?.cancel()
        hotspotJob = null
        hotspotController?.stop()
        hotspotController = null
        _hotspot.value = HotspotState.Idle
        boundPort = 0

        stopSlideshow()
        heartbeatJob?.cancel()
        heartbeatJob = null
        observeJob?.cancel()
        observeJob = null

        // 1. NSD unregister.
        advertiser?.unregister()
        advertiser = null

        // 2. Bye to all clients (best-effort) + 3. close DataChannels + 4. pc.close() each.
        val server = signalingServer
        registry.forEach { handle ->
            serviceScope.launch { runCatching { server?.sendBye(handle.sessionId, "master ended") } }
            syncEngine?.unregisterCmdChannel(handle.sessionId)
            audioStreamer?.unregisterAudioChannel(handle.sessionId)
            masterClocks.remove(handle.sessionId)?.detach()
        }
        peerManager?.closeAll()
        peerManager = null

        // 5. Stop Ktor.
        signalingServer?.stop()
        signalingServer = null

        // 6. player.release().
        playerController?.release()
        playerController = null
        pcmTap?.setOnChunk(null)
        pcmTap = null
        audioStreamer?.reset()
        audioStreamer = null
        syncEngine?.setMasterCallbacks(null)
        syncEngine = null

        // 7. videoSource.release().
        videoSource?.release()
        videoSource = null
        webRtcCore = null

        unregisterThermalListener()
        releaseLocks()

        masterClocks.values.forEach { it.detach() }
        masterClocks.clear()

        _advertise.value = AdvertiseState.Idle
        _endpoint.value = null
        _fingerprint.value = null
        _thermalWarning.value = false

        // Clear the session identity set in startStreaming(). MasterScreen derives its live/
        // "streaming" state from pin.isNotEmpty(); leaving these populated would leave the UI
        // showing a phantom live session after a stop, even though NSD is unregistered and nothing
        // is advertising — so clients could never find this master again until the process died.
        _pin.value = ""
        _sessionLabel.value = ""

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopStreaming()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ---- Wiring: SignalingServer.Callbacks -> MasterPeerManager / registry ----

    private val signalingCallbacks = object : SignalingServer.Callbacks {
        override fun onClientHello(sessionId: String, deviceName: String, isReconnect: Boolean): Boolean {
            if (isReconnect) {
                // Reclaim the encoder slot: tear down the stale peer before re-adding.
                peerManager?.removePeer(sessionId)
                syncEngine?.unregisterCmdChannel(sessionId)
                audioStreamer?.unregisterAudioChannel(sessionId)
                masterClocks.remove(sessionId)?.detach()
            }
            if (!isReconnect && !registry.hasCapacity()) return false
            // Create the outbound peer (pc, channels, transceiver) and begin OFFERING.
            peerManager?.addPeer(sessionId)
            return true
        }

        override fun onAnswer(sessionId: String, sdp: String) {
            peerManager?.onRemoteAnswer(sessionId, sdp)
        }

        override fun onRemoteIce(sessionId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
            peerManager?.onRemoteIce(sessionId, sdpMid, sdpMLineIndex, candidate)
        }

        override fun onClientGone(sessionId: String, reason: String?) {
            peerManager?.removePeer(sessionId)
            syncEngine?.unregisterCmdChannel(sessionId)
            audioStreamer?.unregisterAudioChannel(sessionId)
            masterClocks.remove(sessionId)?.detach()
            registry.remove(sessionId)
        }
    }

    // ---- Wiring: MasterPeerManager.Callbacks -> SignalingServer + sync/clock/audio ----

    private val peerCallbacks = object : MasterPeerManager.Callbacks {
        override suspend fun onLocalIce(sessionId: String, c: IceCandidate) {
            signalingServer?.sendIce(sessionId, c.sdpMid, c.sdpMLineIndex, c.sdp)
        }

        override suspend fun onLocalOffer(sessionId: String, sdp: String) {
            signalingServer?.sendOffer(sessionId, sdp)
        }

        override fun onPeerStateChanged(sessionId: String, state: PeerState) {
            if (state == PeerState.CONNECTED) {
                // If the host is currently paused, re-seek to the current position so ExoPlayer
                // re-renders the paused frame into the shared WebRTC VideoSource for the new peer.
                mainHandler.post {
                    val pc = playerController ?: return@post
                    if (!pc.isPlaying()) {
                        pc.seekTo(pc.currentPositionMs())
                    }
                }
            }
        }

        override fun onCmdChannelOpen(sessionId: String, channel: DataChannel) {
            syncEngine?.registerCmdChannel(sessionId, channel)
        }

        override fun onPingChannelOpen(sessionId: String, channel: DataChannel) {
            val clock = ClockSync(serviceScope)
            clock.attachMasterChannel(channel)
            masterClocks[sessionId] = clock
        }

        override fun onAudioChannelOpen(sessionId: String, channel: DataChannel) {
            audioStreamer?.registerAudioChannel(sessionId, channel)
        }
    }

    // ---- Playback observation ----

    /**
     * Mirrors the controller's playback into [playback] (host UI) and turns every play/pause
     * transition into a Play/Pause broadcast carrying the position at the transition, whatever
     * caused it (host or guest request, audio-focus loss, becoming-noisy, a media button, the end
     * of the video), so guests never wait for the next heartbeat to stop or start. End is sent
     * once per end.
     */
    private fun observePlayback() {
        val pc = playerController ?: return
        val job = SupervisorJob(serviceScope.coroutineContext[Job])
        observeJob = job
        // On main, where the controller publishes: every intermediate state is seen in order and
        // each broadcast is ordered with the Seek/State broadcasts made on main.
        serviceScope.launch(job + Dispatchers.Main.immediate) {
            var wasPlaying = pc.playback.value.playing
            var wasEnded = pc.playback.value.ended
            pc.playback.collect { info ->
                _playback.value = info
                val sync = syncEngine
                if (info.playing != wasPlaying) {
                    wasPlaying = info.playing
                    when {
                        info.playing -> sync?.broadcastPlay(info.positionMs)
                        !info.ended -> sync?.broadcastPause(info.positionMs)
                    }
                }
                if (info.ended && !wasEnded) {
                    wasEnded = true
                    val items = _playlist.value
                    val next = _itemIndex.value + 1
                    if (next < items.size) {
                        showItemInternal(next, autoPlay = true, stopSlideshowOnSwitch = false)
                    } else if (_loopPlaylist.value && items.isNotEmpty()) {
                        showItemInternal(0, autoPlay = true, stopSlideshowOnSwitch = false)
                    } else {
                        sync?.broadcastEnd()
                    }
                } else {
                    wasEnded = info.ended
                }
            }
        }
        val nsd = advertiser ?: return
        serviceScope.launch(job) { nsd.state.collect { _advertise.value = it } }
    }

    // ---- Thermal ----

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService<PowerManager>() ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                videoSource?.adaptOutputFormat(960, 540, 24)
                _thermalWarning.value = true
            }
        }
        thermalListener = listener
        pm.addThermalStatusListener(listener)
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService<PowerManager>() ?: return
        thermalListener?.let { pm.removeThermalStatusListener(it) }
        thermalListener = null
    }

    // ---- Locks ----

    private fun acquireLocks() {
        val pm = getSystemService<PowerManager>()
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_TIMEOUT_MS)
        }

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifi?.createWifiLock(mode, WIFILOCK_TAG)?.apply {
            setReferenceCounted(false)
            acquire()
        }
        multicastLock = wifi?.createMulticastLock(MULTICASTLOCK_TAG)?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    /**
     * "ip:port" for the manual-connect fallback and the join QR. Picks a site-local IPv4 on an
     * up, non-loopback interface. While the master hosts its own hotspot ([preferAp]), AP-like
     * interfaces (`ap0`, `softap0`, `swlan0`, `wlan1/2`) win over the Wi-Fi station; otherwise the
     * first site-local address is used. Falls back to "port N" if no address can be read.
     */
    private fun localEndpoint(port: Int, preferAp: Boolean): String {
        val ip = runCatching {
            val candidates = NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { iface ->
                    iface.inetAddresses.asSequence()
                        .filterIsInstance<Inet4Address>()
                        .filter { it.isSiteLocalAddress }
                        .map { iface.name to it.hostAddress }
                }
                .toList()
            val ap = candidates.firstOrNull { (name, _) -> isApInterface(name) }?.second
            val first = candidates.firstOrNull()?.second
            if (preferAp) ap ?: first else first
        }.getOrNull()
        return if (ip != null) "$ip:$port" else "port $port"
    }

    private fun isApInterface(name: String): Boolean {
        val normalized = name.lowercase()
        return normalized.startsWith("ap") || normalized.startsWith("softap") ||
            normalized.startsWith("swlan") || normalized == "wlan1" || normalized == "wlan2"
    }

    /** Recomputes the advertised endpoint and (re)registers mDNS on the current interface. */
    private fun refreshEndpointAndAdvertising() {
        if (!started || boundPort == 0) return
        _endpoint.value = localEndpoint(boundPort, preferAp = _hotspot.value is HotspotState.Active)
        restartAdvertising()
    }

    /**
     * NSD is bound to the network that was active at registration time. Restart it best-effort
     * when the hotspot comes up or goes away; the QR/typed endpoint remain the reliable path if a
     * device's NsdManager doesn't follow the interface change.
     */
    private fun restartAdvertising() {
        val nsd = advertiser ?: return
        if (!started) return
        serviceScope.launch {
            nsd.unregister()
            withTimeoutOrNull(2_000) {
                nsd.state.first { it is AdvertiseState.Idle || it is AdvertiseState.Failed }
            }
            if (started && advertiser === nsd && boundPort != 0) {
                nsd.register(boundPort, _sessionLabel.value, hostTls?.fingerprintHex)
            }
        }
    }

    // ---- Notification ----

    private fun ensureNotificationChannel() {
        val nm = getSystemService<NotificationManager>() ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SyncStream Master",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Streaming session is active" }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MasterStreamingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SyncStream — streaming")
            .setContentText("Hosting • ${registry.count()} guest(s)")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }

    // ---- Helpers ----

    private fun masterName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun buildSessionLabel(): String = "SyncStream • ${Build.MODEL}"

    private fun generatePin(): String {
        val n = SecureRandom().nextInt(10_000)
        return n.toString().padStart(4, '0')
    }

    companion object {
        const val ACTION_START = "com.syncstream.action.START"
        const val ACTION_STOP = "com.syncstream.action.STOP"
        const val EXTRA_MEDIA_URI = "extra_media_uri"

        private const val MAX_CLIENTS = 4
        private const val MAX_PLAYLIST_ITEMS = 50
        private const val DEFAULT_SLIDESHOW_MS = 5_000L
        // Fixed signaling port so a client's discovered host:port stays valid across master
        // restarts. An ephemeral port (0) changes every session, orphaning any client that
        // resolved the previous one: it then retries a dead port forever ("Connection refused")
        // and hangs on "connecting to master". SignalingServer falls back to an ephemeral port if
        // this one is somehow already in use. Chosen below the Linux ephemeral range (32768+).
        private const val SIGNALING_PORT = 31415
        private const val HEARTBEAT_MS = 1_000L
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60 * 60 * 1000 // 6h safety cap
        private const val CHANNEL_ID = "syncstream_master"
        private const val NOTIFICATION_ID = 1001
        private const val WAKELOCK_TAG = "SyncStream::MasterWakeLock"
        private const val WIFILOCK_TAG = "SyncStream::MasterWifiLock"
        private const val MULTICASTLOCK_TAG = "SyncStream::MasterMulticastLock"
    }
}
