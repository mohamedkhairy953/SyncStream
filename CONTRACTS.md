# SyncStream — Implementation Contracts

This document is the binding API contract for all phase-2 work. Five parallel agents
implement against these signatures **without coordinating**. Do not change a public
signature here without updating this file. Foundation files already written (do not
redefine): `signaling/SignalMessage.kt` (`SignalMessage` sealed type + `SignalJson`),
`sync/SyncMessage.kt` (`SyncMessage` sealed type + `SyncJson`, including master-to-client `ShowPage` and client-to-master `PlayReq`/`PauseReq`/`SeekReq`/`SpeedReq`/`PageReq`), `webrtc/RtcConfigs.kt`,
`ui/theme/Theme.kt` (`SyncStreamTheme`), `SyncStreamApp`, `AppContainer`, `MainActivity`.

## Dependency direction (acyclic — enforce strictly)

```
AppContainer (app-scoped primitives: EglBase, PeerConnectionFactory, appScope, Json)
        ^
        | (provides to)
MasterStreamingService  --composes-->  Ktor SignalingServer, WebRtcCore, MasterPeerManager,
                                       MasterPlayerController, ClockSync, SyncEngine,
                                       AudioStreamer, NsdAdvertiser
        ^
        | (Activity binds; UI observes StateFlows via the binder; UI holds NO core objects)
HostPickScreen / MasterPlayerScreen / MasterViewModel

Client side (no service): ClientViewModel composes SignalingClient, WebRtcCore (shared
factory via AppContainer), ClientPeerManager, ClockSync, SyncEngine, AudioReceiver, NsdDiscoverer.
A guest reaches a room three ways: tap a nearby room on Home and type its 4-digit code (JoinCodeScreen),
enter the code with no room chosen (tried against every discovered room), or scan the join QR
(ScanScreen → JoinLink). A "Trouble connecting?" `host:port:pin` dialog is the cameraless fallback.

Module edges (acyclic): `:app` → `:feature-master`, `:feature-client`, `:design`, `:core`;
`:feature-master` → `:design` (+ capability libs); `:feature-client` → `:design` (+ capability libs).
`:design` depends only on `zxing-core` (implementation, join QR) and `material-icons-extended`
(implementation). **Design-system rule:** colors, type, shapes, spacing and shared components live
in `:design`; no literal `Color(0x…)`, `.sp` font sizes or `RoundedCornerShape(n.dp)` outside it.
```

Rules:
- Only `AppContainer` constructs app-scoped singletons (`EglBase`, `PeerConnectionFactory`).
- `MasterStreamingService` owns ALL master runtime state; the Activity binds and holds nothing.
- UI observes via `StateFlow` exposed on the binder / ViewModel; never reaches into core objects.
- Clock domain everywhere: `android.os.SystemClock.elapsedRealtime()`.
- All WebSocket sends are `Mutex`-guarded. `offset = masterClock - clientClock`.

---

## Package `com.syncstream.core`

### `JoinLink`
```kotlin
// Single source of truth for the master's join-QR payload. Master builds it from its endpoint +
// PIN + TLS certificate fingerprint; client parses a scanned QR back into JoinInfo. parse()
// returns null for any non-SyncStream QR, so the scanner ignores foreign codes. When the master
// shares its own local-only hotspot the QR also carries that hotspot's credentials so the guest
// app can connect and join in one scan.
// Format: syncstream://join?h=<host>&p=<port>&pin=<pin>&fp=<hex>[&ssid=<ssid>&pass=<pass>&wsec=<wpa2|wpa3|open>]
data class JoinInfo(
    val host: String, val port: Int, val pin: String,
    val wifiSsid: String? = null,
    val wifiPassphrase: String? = null,
    val wifiSecurity: String? = null,
    // SHA-256 (hex) of the master's TLS certificate; guests pin it. Null on the manual
    // "host:port:pin" path, which then trusts the certificate on first use for the session.
    val fingerprint: String? = null,
)

object JoinLink {
    fun build(host: String, port: Int, pin: String,
        wifiSsid: String? = null, wifiPassphrase: String? = null,
        wifiSecurity: String? = null, fingerprint: String? = null): String  // QR payload (URI)
    fun parse(text: String): JoinInfo?                         // decode a scanned QR
    fun buildCode(host: String, port: Int, pin: String): String  // "host:port:pin" (TV-typeable)
    fun parseCode(text: String): JoinInfo?                     // accepts the URI OR "host:port:pin"
}
```

### Shared helpers
```kotlin
@Serializable
data class SharedItem(val id: String, val kind: String, val title: String, val size: Long = -1L)

fun formatByteSize(bytes: Long): String   // "512 B", "3.4 KB", "12.0 MB"; "–" for negative/unknown
// 0-based page of a PdfRenderer onto a white ARGB bitmap, longest side ≤ maxDim. Caller holds
// the lock (PdfRenderer: one open page at a time, not thread-safe). Null when out of range/fails.
fun renderPdfPage(renderer: PdfRenderer, page: Int, maxDim: Int = 2048): Bitmap?
```

---

## Package `com.syncstream.discovery`

### `NsdAdvertiser`
```kotlin
class NsdAdvertiser(private val context: Context)

// Advertises "_syncstream._tcp" on the given signaling port with a session label TXT record and
// the master's TLS certificate fingerprint ("fp") TXT record, so guests that discover the room
// can pin its WSS/HTTPS identity without scanning the QR. Holds a MulticastLock for the duration
// of registration. Idempotent re-register is a no-op.
fun register(port: Int, sessionLabel: String, fingerprint: String? = null)
fun unregister()

val state: StateFlow<AdvertiseState>   // Idle | Registering | Registered(serviceName) | Failed(errorCode)
```
```kotlin
sealed interface AdvertiseState {
    data object Idle : AdvertiseState
    data object Registering : AdvertiseState
    data class Registered(val serviceName: String) : AdvertiseState
    data class Failed(val errorCode: Int) : AdvertiseState
}
```
Behavior: service type `_syncstream._tcp`; TXT key `label` carries `sessionLabel`. Acquire
`MulticastLock` before `registerService`, release on `unregister`.

### `NsdDiscoverer`
```kotlin
class NsdDiscoverer(private val context: Context)

// Browses for "_syncstream._tcp". Resolves serially via an internal queue with
// FAILURE_ALREADY_ACTIVE retry. Holds a MulticastLock while discovering.
fun start()
fun stop()

val services: StateFlow<List<DiscoveredService>>  // de-duplicated by serviceName
val state: StateFlow<DiscoveryState>               // Idle | Discovering | Failed(errorCode)
```
```kotlin
data class DiscoveredService(
    val serviceName: String,
    val host: String,      // resolved IPv4 literal
    val port: Int,
    val label: String?,    // TXT "label"
    val fingerprint: String? = null,   // TXT "fp" master TLS certificate fingerprint
)
sealed interface DiscoveryState {
    data object Idle : DiscoveryState
    data object Discovering : DiscoveryState
    data class Failed(val errorCode: Int) : DiscoveryState
}
```
Behavior: serialize `resolveService` calls; on `FAILURE_ALREADY_ACTIVE` re-enqueue with backoff.
On resolve failure surface a "check router AP isolation" diagnostic through `state`/logging.

---

## Package `com.syncstream.signaling`

### `ClientFsm`
```kotlin
// Per-client signaling+peer lifecycle state. Pure state holder, no I/O.
enum class PeerState { NEW, OFFERING, CONNECTED, FAILED, CLOSED }

class ClientFsm(val clientId: String) {
    val state: StateFlow<PeerState>
    fun transition(to: PeerState)          // logs + validates legal edges; illegal edge is ignored+logged
    fun canTransition(to: PeerState): Boolean
}
```
Legal edges: NEW->OFFERING->CONNECTED; any->FAILED; any->CLOSED; FAILED->OFFERING (ICE restart path).

### `ClientRegistry`
```kotlin
// Thread-safe registry of connected clients on the master. Hard cap 4.
class ClientRegistry(private val maxClients: Int = 4)

data class ClientHandle(
    val sessionId: String,
    val deviceName: String,
    val fsm: ClientFsm,
    val session: WebSocketSession,   // io.ktor.websocket.WebSocketSession
)

val clients: StateFlow<List<ClientHandle>>           // observable snapshot for UI
fun count(): Int
fun hasCapacity(): Boolean
fun get(sessionId: String): ClientHandle?
fun add(handle: ClientHandle): Boolean               // false if at capacity
fun remove(sessionId: String): ClientHandle?
fun forEach(action: (ClientHandle) -> Unit)
```
Behavior: reconnect by `sessionId` must `remove` the stale handle (caller tears down its
PeerConnection first to reclaim the encoder slot) before `add`.

### `SignalingServer`
```kotlin
// Ktor 3.5 embedded WebSocket server (Netty engine; CIO server cannot serve TLS). TLS ONLY:
// WSS + HTTPS share one sslConnector using the master's pinned self-signed certificate (tls);
// nothing listens in cleartext. Route "/ws", one coroutine per client. PIN-gated: a wrong PIN
// yields Bye("bad pin") + close, and 5 consecutive wrong PINs from one remote address trip a
// PinThrottle lockout (30 s, answered with Bye("too many attempts") without revealing the PIN's
// validity). Mutex-guarded sends per session. Constructed and owned by the service.
class SignalingServer(
    private val pin: String,
    private val masterName: String,
    private val tls: HostTlsConfig,   // master's self-signed cert + SHA-256 fingerprint
    private val registry: ClientRegistry,
    private val callbacks: Callbacks,
    private val scope: CoroutineScope,
)

interface Callbacks {
    // Called after a valid Hello + Welcome. Returns false to reject (e.g., at capacity).
    fun onClientHello(sessionId: String, deviceName: String, isReconnect: Boolean): Boolean
    fun onAnswer(sessionId: String, sdp: String)
    fun onRemoteIce(sessionId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String)
    fun onClientGone(sessionId: String, reason: String?)
}

fun start(port: Int): Int            // binds; returns the actual bound port
fun stop()

// Outbound (master -> a specific client), all Mutex-guarded:
suspend fun sendOffer(sessionId: String, sdp: String)
suspend fun sendIce(sessionId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String)
suspend fun sendBye(sessionId: String, reason: String?)

// Payloads served at GET /media (photos, PDFs, generic files) and playlist served at GET /playlist.
@Volatile var currentMedia: MediaPayload?
fun registerMedia(payload: MediaPayload)
fun clearMedia()
@Volatile var currentPlaylist: List<SharedItem>
```
```kotlin
// Streamed from a fresh InputStream per request, so several guests can download concurrently
// without the master buffering the file in RAM.
data class MediaPayload(val id: String, val name: String, val mimeType: String,
    val sizeBytes: Long /* -1 unknown */, val openStream: () -> InputStream?)
```
Behavior: validates `Hello.pin` == `pin`; wrong PIN -> `Bye("bad pin")` + close. Generates a
`sessionId` (or reuses `Hello.clientId` on reconnect, signalling `isReconnect=true`). Uses
`SignalJson` for (de)serialization.

`GET /media?id=<mediaId>` on the same port: authorised by the PIN in the `X-SyncStream-Pin`
header or a live session id in the `X-SyncStream-Session` header (else 403) — auth never
travels in the URL, so it cannot leak into logs or proxies. The `X-SyncStream-Session` value is
accepted only while that session has a live outbound. Looks `id` up in the registered media map
(falling back to `currentMedia` when `id` is omitted; 404 when unknown). Responds
with `Content-Type`, `Content-Disposition: inline; filename=…`, `Accept-Ranges: bytes` and, when
the size is known, `Content-Length`. A single `Range: bytes=start-[end]` is honoured with 206 +
`Content-Range` (416 past the end); multi-range or unknown-size requests get the full body.

`GET /playlist`: authorised by the same headers; responds with `currentPlaylist`
encoded as JSON (`List<SharedItem>`).

### `HostCertificates` / `PinnedTrustManager` / `PinThrottle`
```kotlin
// Master's TLS identity: a self-signed certificate generated via ktor-network-tls-certificates,
// persisted as a PKCS#12 keystore in the app's private storage (created on first hosting, reused
// every later session so the fingerprint stays stable across rooms).
data class HostTlsConfig(val keyStore: KeyStore, val alias: String, val password: String,
    val fingerprintHex: String)   // lowercase hex SHA-256 of the certificate's DER encoding

object HostCertificates {
    fun getOrCreate(storeFile: File, passwordFile: File): HostTlsConfig
    fun fingerprintOf(certificate: X509Certificate): String
}

// Trust manager pinning the master by fingerprint (QR "fp"/NSD "fp"). A null fingerprint (the
// manual host:port:pin path) accepts the first presented certificate for the process lifetime —
// trust on first use: protected against passive sniffing, not an active man-in-the-middle.
class PinnedTrustManager(private val expectedFingerprint: String?) : X509TrustManager

// Per-remote-address wrong-PIN limiter used by the Hello gate (pure JVM, injectable clock;
// unit-tested). maxFailures consecutive failures -> lockoutMs lockout; success clears.
class PinThrottle(
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 30_000L,
)
```

### `SignalingClient`
```kotlin
// Ktor CIO WebSocket client (client devices). Dials wss:// over TLS with the master's certificate
// pinned by `fingerprint` (from the join QR or NSD record); a null fingerprint — the manual
// host:port:pin path — trusts the first certificate for the process lifetime (TOFU).
// Media/playlist GETs use https:// with the same pinned trust and header auth. Mutex-guarded sends.
class SignalingClient(
    private val host: String,
    private val port: Int,
    private val pin: String,
    private val fingerprint: String? = null,   // SHA-256 hex of the master's certificate
    private val deviceName: String,
    private val callbacks: Callbacks,
    private val scope: CoroutineScope,
)

interface Callbacks {
    fun onWelcome(sessionId: String, masterName: String)
    fun onOffer(sdp: String)
    fun onRemoteIce(sdpMid: String?, sdpMLineIndex: Int, candidate: String)
    fun onClosed(reason: String?)
    fun onError(t: Throwable)
}

// Pass a prior sessionId to attempt reconnect (master reclaims its slot).
fun connect(previousSessionId: String? = null)
fun disconnect(reason: String? = null)

suspend fun sendAnswer(sdp: String)
suspend fun sendIce(sdpMid: String?, sdpMLineIndex: Int, candidate: String)

// GET /media on the master (https://, PIN in the X-SyncStream-Pin header) into destFile
// (64 KB chunks on Dispatchers.IO, never in RAM). onProgress(bytesRead, totalBytes /* -1
// unknown */). A leftover destFile.part is resumed with a
// Range request (206) or restarted (200). True once the whole payload is in destFile.
suspend fun downloadMediaResult(mediaId: String, destFile: File,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }): MediaDownloadResult
suspend fun downloadMedia(mediaId: String, destFile: File,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }): Boolean
suspend fun fetchPlaylist(): List<SharedItem>?   // GET /playlist, same header auth

val connection: StateFlow<ConnectionState>   // Disconnected | Connecting | Connected(sessionId) | Rejected(reason)
```
```kotlin
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val sessionId: String) : ConnectionState
    data class Rejected(val reason: String?) : ConnectionState
}
```

---

## Package `com.syncstream.webrtc`

All WebRTC types are `org.webrtc.*`. `RtcConfigs.lanConfig()` already provides the
`RTCConfiguration`. The shared `EglBase`/`PeerConnectionFactory` come from `AppContainer`.

### `PeerObserverAdapter`
```kotlin
// Adapts org.webrtc.PeerConnection.Observer to lambdas so managers stay terse.
// Unused callbacks default to no-ops.
class PeerObserverAdapter(
    val onIceCandidate: (IceCandidate) -> Unit = {},
    val onIceConnectionChange: (PeerConnection.IceConnectionState) -> Unit = {},
    val onConnectionChange: (PeerConnection.PeerConnectionState) -> Unit = {},
    val onDataChannel: (DataChannel) -> Unit = {},
    val onTrack: (RtpTransceiver) -> Unit = {},
    val onRenegotiationNeeded: () -> Unit = {},
) : PeerConnection.Observer
```

### `WebRtcCore`
```kotlin
// Thin factory wrapper around the app-scoped PeerConnectionFactory + EglBase. Holds NO
// per-peer state. One instance shared by master/client managers.
class WebRtcCore(
    val factory: PeerConnectionFactory,   // from AppContainer
    val eglBase: EglBase,                 // from AppContainer
)

fun createPeerConnection(observer: PeerConnection.Observer): PeerConnection?  // uses RtcConfigs.lanConfig()
fun newSurfaceTextureHelper(threadName: String = "CaptureThread"): SurfaceTextureHelper
fun createVideoSource(isScreencast: Boolean = true): VideoSource
fun createVideoTrack(id: String, source: VideoSource): VideoTrack
```

### `ExoSurfaceVideoSource`
```kotlin
// Bridges ExoPlayer-rendered frames into ONE WebRTC VideoSource/VideoTrack (master only).
// Owns a SurfaceTextureHelper + Surface. createVideoSource(isScreencast = true).
class ExoSurfaceVideoSource(private val core: WebRtcCore)

val videoTrack: VideoTrack            // the single track fanned to all peers
val surface: Surface                  // pass to ExoPlayer.setVideoSurface(...)

// MANDATORY before frames flow; driven from Player.Listener.onVideoSizeChanged.
fun setTextureSize(width: Int, height: Int)
// Default output cap; SEVERE thermal -> adaptOutputFormat(960,540,24).
fun adaptOutputFormat(width: Int, height: Int, fps: Int)   // default 1280x720x30
fun addPreviewSink(sink: VideoSink)   // master local preview = videoTrack.addSink(previewRenderer)
fun removePreviewSink(sink: VideoSink)
fun release()                          // stopListening + dispose helper + surface (NOT the factory)
```
Behavior: `helper.startListening { frame -> videoSource.capturerObserver.onFrameCaptured(frame) }`.
Ignore `VideoSize.unappliedRotationDegrees` (deprecated, always 0).

### `MasterPeerManager`
```kotlin
// Owns up to 4 outbound PeerConnections, each sending the ONE shared VideoTrack SEND_ONLY,
// plus the three DataChannels ("cmd","ping","audio") per client. Master is ALWAYS the offerer.
class MasterPeerManager(
    private val core: WebRtcCore,
    private val sharedTrack: VideoTrack,
    private val callbacks: Callbacks,
    private val scope: CoroutineScope,
)

interface Callbacks {
    suspend fun onLocalIce(sessionId: String, c: IceCandidate)     // -> SignalingServer.sendIce
    suspend fun onLocalOffer(sessionId: String, sdp: String)       // -> SignalingServer.sendOffer
    fun onPeerStateChanged(sessionId: String, state: PeerState)
    fun onCmdChannelOpen(sessionId: String, channel: DataChannel)  // SyncEngine attaches here
    fun onPingChannelOpen(sessionId: String, channel: DataChannel) // ClockSync attaches here
    fun onAudioChannelOpen(sessionId: String, channel: DataChannel)// AudioStreamer attaches here
}

fun addPeer(sessionId: String)                       // creates pc, channels, transceiver; starts OFFERING
fun onRemoteAnswer(sessionId: String, sdp: String)
fun onRemoteIce(sessionId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String)
fun removePeer(sessionId: String)                    // reverse-order teardown of one peer
fun activeCount(): Int
fun setBitrateForPeerCount()                         // per-peer maxBitrate = min(8_000_000, 40_000_000 / N)
suspend fun getInboundStats(sessionId: String): RTCStatsReport?
fun closeAll()
```
Behavior per peer: `pc.addTransceiver(track, RtpTransceiverInit(SEND_ONLY))`;
`degradationPreference = MAINTAIN_RESOLUTION`; `setCodecPreferences` preferring H264, keep VP8.
Buffer remote ICE until `setRemoteDescription` completes. ICE restart (not rebuild) on
FAILED/DISCONNECTED after a 5s grace. DataChannel inits: cmd `ordered=true`; ping `ordered=false`;
audio `ordered=false, maxRetransmits=0`.

### `ClientPeerManager`
```kotlin
// One inbound PeerConnection on a client. Answerer only. Receives the video track + 3 channels.
class ClientPeerManager(
    private val core: WebRtcCore,
    private val callbacks: Callbacks,
    private val scope: CoroutineScope,
)

interface Callbacks {
    suspend fun onLocalIce(c: IceCandidate)          // -> SignalingClient.sendIce
    suspend fun onLocalAnswer(sdp: String)           // -> SignalingClient.sendAnswer
    fun onRemoteVideoTrack(track: VideoTrack)        // ClientScreen renders this
    fun onCmdChannel(channel: DataChannel)
    fun onPingChannel(channel: DataChannel)
    fun onAudioChannel(channel: DataChannel)
    fun onPeerStateChanged(state: PeerState)
}

fun onRemoteOffer(sdp: String)                       // setRemoteDescription -> createAnswer -> onLocalAnswer
fun onRemoteIce(sdpMid: String?, sdpMLineIndex: Int, candidate: String)
fun close()
```

---

## Package `com.syncstream.player`

### `MasterPlayerController`
```kotlin
// Wraps a Media3 ExoPlayer. Renders into ExoSurfaceVideoSource.surface AND plays audio
// locally. Drives setTextureSize from onVideoSizeChanged. Owns a media3 MediaSession
// (legitimizes the FGS mediaPlayback type). Constructed/owned by the service.
class MasterPlayerController(
    private val context: Context,
    private val videoSource: ExoSurfaceVideoSource,
    private val pcmTap: PcmTapProcessor,
)

val player: ExoPlayer
val mediaSession: MediaSession

val playback: StateFlow<PlaybackInfo>    // playing, positionMs, durationMs, ended, kind

fun setMediaUri(uri: Uri, kind: String = "video")   // OpenDocument uri; loads PAUSED at 0 (playWhenReady=false); kind = presentation type
fun play()
fun pause()
fun seekTo(positionMs: Long)
fun currentPositionMs(): Long
fun durationMs(): Long
fun isPlaying(): Boolean
fun setLoop(enabled: Boolean)            // STATE_ENDED -> seek-to-0, keeps playing, then onLoop
fun setOnLoop(listener: (() -> Unit)?)   // main thread, per loop restart; service broadcasts Seek(0)
fun refresh()                            // re-sample the live state into playback (main thread)
fun release()
```
```kotlin
data class PlaybackInfo(
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val ended: Boolean,
    val speed: Float = 1f,
    val kind: String = "video",   // presentation type: "video" | "audio" (M1); more in docs/plan-shareable-content.md
)
```
Behavior: build `ExoPlayer` with a `DefaultAudioSink` chain containing `pcmTap` (Tee/custom
AudioProcessor). `onVideoSizeChanged -> videoSource.setTextureSize(w,h)`. Surface set via
`player.setVideoSurface(videoSource.surface)`. STATE_ENDED surfaces through `playback.ended`.
`playback.playing` is the playback intent (playWhenReady, not suppressed, READY or BUFFERING) and
is republished on every isPlaying / playWhenReady / suppression change, so ExoPlayer's own pauses
(audio focus, becoming-noisy, MediaSession media buttons, end) reach it too.

### `PcmTapProcessor`
```kotlin
// Media3 AudioProcessor inserted in the DefaultAudioSink chain. Taps decoded PCM, resamples/
// downmixes to 48kHz/16-bit/mono, emits 20ms chunks. Pass-through to local speakers unchanged.
class PcmTapProcessor

// AudioStreamer registers here; called on the audio thread with a ready 20ms mono frame.
fun setOnChunk(listener: ((pcm: ByteArray, masterClockMs: Long) -> Unit)?)
// (Implements androidx.media3.common.audio.AudioProcessor; standard members not re-listed.)
```
Output format target: 48000 Hz, 16-bit, mono, 20 ms (960 samples / 1920 bytes) per chunk.

---

## Package `com.syncstream.sync`

### `ClockSync`
```kotlin
// Estimates offset = masterClock - clientClock via Ping/Pong over the "ping" DataChannel.
// Client side drives pings; master side just replies (stamping t1 before send).
class ClockSync(private val scope: CoroutineScope)

// CLIENT: attach the ping channel; begins 10-ping burst @100ms then every 2s.
fun attachClientChannel(channel: DataChannel)
// MASTER: attach the ping channel; auto-replies Pong(t0, t1=elapsedRealtime()).
fun attachMasterChannel(channel: DataChannel)
fun detach()

val offsetMs: StateFlow<Long>        // EWMA(alpha=0.1) of median offset; masterClock - clientClock
val rttMs: StateFlow<Long>           // median of 5 lowest-RTT samples
```
Behavior: keep 5 lowest-RTT of each burst, take median; `rtt = t2 - t0`,
`offset = t1 - (t0 + t2) / 2`. Uses `SyncJson`.

### `SyncEngine`
```kotlin
// Master: broadcasts Play/Pause/Seek/ShowPage/ShowItem/End + a State heartbeat (every 1s) on "cmd".
//   Also observes incoming client requests (PlayReq/PauseReq/SeekReq/SpeedReq/PageReq/ItemReq) and
//   forwards them to Callbacks.
// Client: consumes commands and computes the displayed playhead using ClockSync.offset.
//   Can also send playback/page/item requests back to the master on the same channel.
// State carries the presentation: mediaKind ("video" | "audio" | "image" | "pdf" | "file"),
//   mediaTitle, mediaId (payload at GET /media), mediaPage/mediaPageCount (0-based PDF page;
//   0/0 when not paged), mediaSize (bytes, -1 unknown), itemIndex/itemCount/playlistVersion
//   (playlist index/size/version) and slideshow (photo slideshow active). All additive with
//   defaults — old clients ignore them via ignoreUnknownKeys. See docs/plan-shareable-content.md.
class SyncEngine(private val scope: CoroutineScope)

interface Callbacks {
    fun onClientPlay(positionMs: Long)
    fun onClientPause(positionMs: Long)
    fun onClientSeek(positionMs: Long)
    fun onClientSpeed(speed: Float)
    fun onClientPage(page: Int) {}        // default no-op
    fun onClientItem(index: Int) {}       // default no-op
}

fun setMasterCallbacks(callbacks: Callbacks?)

// ---- Master side ----
fun registerCmdChannel(sessionId: String, channel: DataChannel)   // also observes incoming client requests
fun unregisterCmdChannel(sessionId: String)
fun broadcastPlay(positionMs: Long)        // stamps masterClockMs = elapsedRealtime()
fun broadcastPause(positionMs: Long)
fun broadcastSeek(positionMs: Long)
fun broadcastState(playing: Boolean, positionMs: Long, durationMs: Long, speed: Float = 1f,
    mediaKind: String = "video", mediaTitle: String? = null, mediaId: String? = null,
    mediaPage: Int = 0, mediaPageCount: Int = 0, mediaSize: Long = -1L,
    itemIndex: Int = 0, itemCount: Int = 1, playlistVersion: Int = 0,
    slideshow: Boolean = false)   // heartbeat caller every 1s
fun broadcastShowPage(page: Int)           // immediate page flip; the heartbeat repeats it
fun broadcastShowItem(index: Int)          // immediate playlist item switch; the heartbeat repeats it
fun broadcastEnd()

// ---- Client side ----
fun attachClientCmdChannel(channel: DataChannel, clock: ClockSync)
val clientPlayhead: StateFlow<PlayheadInfo>   // computed display playhead, clamped to duration
fun sendPlayRequest(positionMs: Long)         // client -> master: request play
fun sendPauseRequest(positionMs: Long)        // client -> master: request pause
fun sendSeekRequest(positionMs: Long)         // client -> master: request seek
fun sendSpeedRequest(speed: Float)            // client -> master: request speed
fun sendPageRequest(page: Int)                // client -> master: request PDF page
fun sendItemRequest(index: Int)               // client -> master: request playlist item
```
```kotlin
data class PlayheadInfo(
    val playing: Boolean,
    val positionMs: Long,    // clamped [0, durationMs]
    val durationMs: Long,
    val speed: Float = 1f,
    val mediaKind: String = "video",    // mirrors State.mediaKind
    val mediaTitle: String? = null,     // mirrors State.mediaTitle
    val mediaId: String? = null,        // mirrors State.mediaId
    val mediaPage: Int = 0,             // mirrors State.mediaPage (ShowPage updates it at once)
    val mediaPageCount: Int = 0,
    val mediaSize: Long = -1L,
    val itemIndex: Int = 0,
    val itemCount: Int = 1,
    val playlistVersion: Int = 0,
    val slideshow: Boolean = false,
)
```
Client playhead = `state.positionMs + (if playing) (clientNow + offset - state.masterClockMs)`,
clamped to `[0, duration]`. A `ShowPage` re-publishes the last State with the new page (no clock
involved). Uses `SyncJson`.

### `AudioStreamer` (master)
```kotlin
// Sends 20ms PCM frames (from PcmTapProcessor) as BINARY DataChannel frames on "audio"
// (ordered=false, maxRetransmits=0). Frame = header{seq:Int, masterClockMs:Long} + pcm bytes.
class AudioStreamer

fun registerAudioChannel(sessionId: String, channel: DataChannel)
fun unregisterAudioChannel(sessionId: String)
fun onPcmChunk(pcm: ByteArray, masterClockMs: Long)   // wire PcmTapProcessor.setOnChunk to this
fun reset()
```
Header is 12 bytes big-endian: `seq` (Int) then `masterClockMs` (Long), followed by raw PCM.

### `AudioReceiver` (client)
```kotlin
// Receives binary "audio" frames; AudioTrack streaming mode, 60-80ms ring buffer, zero-fill
// lost seq, playout scheduled with ClockSync.offset. DEFAULT MUTED.
class AudioReceiver(private val clock: ClockSync)

fun attachAudioChannel(channel: DataChannel)
fun setMuted(muted: Boolean)            // default true (muted)
val muted: StateFlow<Boolean>
fun start()
fun stop()                              // release AudioTrack
```
Format: 48kHz / 16-bit / mono. Parse the 12-byte header, schedule playout at
`masterClockMs - offset` in client time; zero-fill gaps by `seq`.

---

## Package `com.syncstream.hotspot` (`:feature-master`)

### `HotspotController`
```kotlin
data class HotspotInfo(val ssid: String, val passphrase: String?, val security: String)
// security: "wpa2" | "wpa3" | "open" — the guest's WifiNetworkSpecifier uses it.

sealed interface HotspotState {
    data object Idle : HotspotState
    data object Starting : HotspotState
    data class Active(val info: HotspotInfo) : HotspotState
    data class Failed(val message: String) : HotspotState
}

// Owns WifiManager.startLocalOnlyHotspot (API 26+). On Android 16.1+ the app resolves
// SoftApConfiguration.Builder#setPassphrase at runtime and starts the hotspot with an 8-digit
// numeric password; if that API is absent (Android 12/15) it falls back to the system-generated
// password. The actual SSID/passphrase are published in Active. The invite sheet embeds them in
// the join QR so guests do not need to type them.
// Permission is requested by the invite sheet:
//   Android 13+  -> NEARBY_WIFI_DEVICES (manifest, neverForLocation)
//   Android 12L- -> ACCESS_FINE_LOCATION (maxSdkVersion=32) + location services on
// start() also requires CHANGE_WIFI_STATE (normal).
class HotspotController(context: Context) {
    val state: StateFlow<HotspotState>
    fun start()
    fun stop()
}
```

---

## Package `com.syncstream.service`

### `MasterStreamingService`
```kotlin
// Foreground service (type mediaPlayback). Owns ALL master runtime: NsdAdvertiser,
// SignalingServer, ClientRegistry, WebRtcCore, ExoSurfaceVideoSource, MasterPeerManager,
// MasterPlayerController (+ MediaSession), ClockSync(s), SyncEngine, AudioStreamer.
// Holds PARTIAL_WAKE_LOCK + WifiLock. Activity binds via LocalBinder and only observes.
class MasterStreamingService : LifecycleService() {

    inner class LocalBinder : Binder { fun service(): MasterStreamingService }

    // ---- Observable state for the host screens ----
    val pin: StateFlow<String>                    // 4-digit
    val sessionLabel: StateFlow<String>
    val clients: StateFlow<List<ClientHandle>>    // delegates ClientRegistry.clients
    val playback: StateFlow<PlaybackInfo>         // delegates MasterPlayerController.playback
    val advertise: StateFlow<AdvertiseState>
    val endpoint: StateFlow<String?>              // "ip:port" for manual connect, null when not hosting
    val fingerprint: StateFlow<String?>          // SHA-256 hex of the host's TLS certificate, null when not hosting
    val hotspot: StateFlow<HotspotState>          // master's optional local-only hotspot
    val thermalWarning: StateFlow<Boolean>        // true after SEVERE downscale
    val notificationsDenied: StateFlow<Boolean>
    val mediaPage: StateFlow<Int>                 // current 0-based PDF page (0 otherwise)
    val mediaPageCount: StateFlow<Int>            // PDF page count (0 otherwise)
    val playlist: StateFlow<List<SharedItem>>     // shared items (1..50)
    val itemIndex: StateFlow<Int>                 // 0-based active item in playlist
    val loopPlaylist: StateFlow<Boolean>          // wrap playlist to index 0 on end / slideshow
    val slideshow: StateFlow<Boolean>             // true while photo slideshow timer is running

    // ---- Commands from UI ----
    fun setMediaUri(uri: Uri, kind: String = "video", title: String? = null)   // load single-item playlist paused at 0
    fun setPlaylist(uris: List<Uri>, kinds: List<String>, titles: List<String?> = emptyList()) // register up to 50 items (kinds[i] = kind of uris[i], may mix), showItem(0)
    fun showItem(index: Int, autoPlay: Boolean = false) // switch active item in playlist + broadcast ShowItem + State
    fun showPage(page: Int)                       // PDF only: clamp, update mediaPage, broadcast ShowPage
    fun startStreaming()                          // start FGS, NSD register, Ktor start, wakelocks; no-op once live
    fun play(); fun pause(); fun seekTo(positionMs: Long)   // main thread
    fun setLoop(enabled: Boolean); fun setLoopPlaylist(enabled: Boolean); fun setSpeed(speed: Float)
    fun setSlideshow(enabled: Boolean, intervalMs: Long = 5_000L)   // photos only; stops when it lands on a non-photo item
    fun startHotspot(); fun stopHotspot()         // optional local-only hotspot (UI requests permission)
    fun stopStreaming()                           // teardown in strict reverse order (see below)
}
```
Every pick publishes a `MediaPayload` (id = hash of the uri, name/mime/size from the
`ContentResolver`, a fresh `openInputStream` per request) as `SignalingServer.currentMedia`, so
guests fetch photos, PDFs and files from `GET /media` at original quality; `:webrtc` carries only
video. Non-timed kinds clear the player (no video frames are streamed). A guest `PageReq` lands in
`showPage` on the main thread. A playlist may mix kinds: the heartbeat's `mediaKind`, the player
load and the PDF page count always follow the **active item's** kind. Auto-advance after a timed
item ends moves to the next item whatever its kind (a photo/PDF/file then stays shown until someone
navigates); the photo slideshow advances only across photos and stops on a non-photo item.
The optional hotspot (`HotspotController` owned by the service) is closed by `stopStreaming()`.
When it becomes Active/Idle the service recomputes `endpoint` preferring the SoftAP interface
(`ap0`, `softap0`, `swlan0`, `wlan1/2`), re-registers NSD best-effort, and the invite sheet puts
the hotspot SSID/passphrase/security into the join QR. While the hotspot is active the endpoint
is the AP address, which is what the QR and manual code use.
Teardown order (strict): NSD unregister -> `Bye` to all -> close DataChannels -> `pc.close()`
each -> stop Ktor -> `player.release()` -> `videoSource.release()`. EglBase + factory stay
app-scoped (never released here). Wires: `SignalingServer.Callbacks` -> `MasterPeerManager`;
`MasterPeerManager.Callbacks` cmd/ping/audio channel opens -> `SyncEngine`/`ClockSync`/
`AudioStreamer`; `PcmTapProcessor.setOnChunk` -> `AudioStreamer.onPcmChunk`. Every
`playback.playing` transition (whatever caused it) is broadcast as `Play`/`Pause` with the
position at the transition, and `End` once per end; `play()`/`pause()` only drive the player.
Guest requests (`SyncEngine.Callbacks`, called on the WebRTC thread) are posted to the main thread.
The playback observer and the 1 s heartbeat (which calls `MasterPlayerController.refresh()` and
broadcasts that snapshot) both run on the main thread, so broadcasts stay ordered; the observers
are cancelled in `stopStreaming()`. A loop restart broadcasts `Seek(0)`. Registers
`PowerManager.OnThermalStatusChangedListener`: SEVERE -> `videoSource.adaptOutputFormat(960,540,24)`
+ set `thermalWarning`. FGS startup: requires POST_NOTIFICATIONS; if denied, set
`notificationsDenied` (UI shows banner + stop control). The ongoing notification shows
"Hosting • N guest(s)" with `VISIBILITY_PRIVATE` — the room PIN never appears on the lock screen.
The host's TLS identity (`HostCertificates.getOrCreate` over app-private
`filesDir/syncstream-host.p12`) is created on first hosting and reused thereafter; its
fingerprint is published in the join QR (`fp=`), the NSD `fp` TXT record and the invite sheet.

Intent action constants (companion):
```kotlin
companion object {
    const val ACTION_START = "com.syncstream.action.START"
    const val ACTION_STOP  = "com.syncstream.action.STOP"
    const val EXTRA_MEDIA_URI = "extra_media_uri"
}
```

---

## Package `com.syncstream.ui.theme` (`:design`)

```kotlin
@Composable fun SyncStreamTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit)

object SyncTheme { val colors: SyncExtendedColors @Composable get() }   // non-Material tokens
data class SyncExtendedColors(
    val success: Color, val warning: Color,
    val scrim: Color, val onScrim: Color, val onScrimMuted: Color, val scrimPill: Color,   // video overlays
)
object SyncSpacing { val xs = 4.dp; val s = 8.dp; val m = 12.dp; val l = 16.dp; val xl = 24.dp; val xxl = 32.dp }
object SyncShapes { val pill: Shape }        // Material shapes via MaterialTheme.shapes
object SyncMotion                             // durations, e.g. OVERLAY_FADE_MS
object SyncTextStyles                         // extra text styles beyond MaterialTheme.typography
```

## Package `com.syncstream.ui.components` (`:design`)

Every public component has light and dark `@Preview`s wrapped in `SyncStreamTheme`.

```kotlin
enum class BannerTone { Info, Warning, Error }
@Composable fun InfoBanner(title: String, body: String, modifier: Modifier = Modifier,
    tone: BannerTone = BannerTone.Info, actions: @Composable RowScope.() -> Unit = {})

@Composable fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    large: Boolean = false, enabled: Boolean = true, icon: ImageVector? = null)
@Composable fun SecondaryButton(/* same parameters as PrimaryButton */)

@Composable fun CodeSlots(code: String, modifier: Modifier = Modifier, length: Int = 4, error: Boolean = false)
@Composable fun NumericKeypad(onDigit: (Char) -> Unit, onBackspace: () -> Unit, modifier: Modifier = Modifier)

@Composable fun ConfirmDialog(title: String, body: String, confirmText: String, onConfirm: () -> Unit,
    onDismiss: () -> Unit, destructive: Boolean = false, dismissText: String = "Cancel")
@Composable fun EmptyState(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {})

@Composable fun GuestAvatar(name: String, modifier: Modifier = Modifier)
@Composable fun GuestAvatarRow(names: List<String>, modifier: Modifier = Modifier)
@Composable fun JoinQr(content: String, modifier: Modifier = Modifier, size: Dp = 160.dp)

enum class StatusTone { Neutral, Success, Warning }
@Composable fun RoomChip(code: String, onClick: () -> Unit, modifier: Modifier = Modifier)
@Composable fun StatusPill(text: String, modifier: Modifier = Modifier, tone: StatusTone = StatusTone.Neutral,
    icon: ImageVector? = null, onClick: (() -> Unit)? = null)

@Composable fun PlayerOverlayScaffold(visible: Boolean, onTap: () -> Unit, video: @Composable () -> Unit,
    topBar: @Composable RowScope.() -> Unit, bottomBar: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier, centerContent: @Composable BoxScope.() -> Unit = {})
@Composable fun rememberOverlayVisibility(playing: Boolean): OverlayVisibility   // .poke() keeps chrome shown

@Composable fun RoomCard(label: String, subtitle: String, onJoin: () -> Unit, modifier: Modifier = Modifier)
@Composable fun VideoThumbnail(title: String, thumbnail: ImageBitmap?, onClick: () -> Unit, modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Filled.Movie)   // icon shown when there is no thumbnail (pass MediaKinds.icon(kind))
@Composable fun PageControls(page: Int /* 0-based */, pageCount: Int, onPrevious: () -> Unit, onNext: () -> Unit,
    modifier: Modifier = Modifier, label: String = "page") // "n / total" with prev/next, disabled at the ends

object MediaKinds {   // presentation kinds carried as `mediaKind` (VIDEO, AUDIO, IMAGE, PDF, FILE)
    val ALL_MIME_TYPES: Array<String>         // arrayOf("*/*") — the single any-type picker filter
    fun isTimed(kind: String): Boolean        // video/audio
    fun icon(kind: String): ImageVector
    fun noun(kind: String): String            // "video", "song", "photo", "PDF", "file"
    fun kindForMime(mime: String?): String    // video/* -> VIDEO, audio/* -> AUDIO, image/* -> IMAGE, application/pdf -> PDF, else FILE
    fun mimeTypes(kind: String): Array<String>   // per-kind filter for ActivityResultContracts.OpenDocument
}

@Composable fun SeekBar(positionMs: Long, durationMs: Long, onSeek: (Long) -> Unit, modifier: Modifier = Modifier,
    onScrub: () -> Unit = {})
@Composable fun TransportControls(playing: Boolean, onPlayPause: () -> Unit, onRewind: () -> Unit,
    onForward: () -> Unit, modifier: Modifier = Modifier, extra: @Composable RowScope.() -> Unit = {})
@Composable fun SpeedMenu(speed: Float, onSetSpeed: (Float) -> Unit, modifier: Modifier = Modifier)   // 0.5, 0.75, 1, 1.25, 1.5, 2x
fun formatPlaybackTime(ms: Long): String
```

## Package `com.syncstream.ui` (`:app`)

### `HomeScreen`
```kotlin
@Composable
fun HomeScreen(onHost: () -> Unit, onJoinRoom: (RoomTarget) -> Unit, onScan: () -> Unit, onEnterCode: () -> Unit)
```
Start destination. Title, live `NearbyRoomsSection`, primary **Host a room**, secondary **Scan QR**
(hidden without `FEATURE_CAMERA_ANY`) and **Enter code**. Nav routes are documented in `MainActivity`:
`home`, `masterGraph{hostPick, masterPlayer}`, `guestGraph{joinCode?host&port&label&fp, scan, watch}`;
`MasterViewModel` / `ClientViewModel` are scoped to their graph entry, and every End room / Leave
pops to `home` (End room calls `stopStreaming()` first).

## Package `com.syncstream.ui.master`

### `MasterViewModel`
```kotlin
// Binds MasterStreamingService and exposes its StateFlows to the host screens. Holds the
// ServiceConnection; does NOT own core objects. Handles the file picker result + persistable
// permission, POST_NOTIFICATIONS rationale state.
class MasterViewModel(app: Application) : AndroidViewModel(app) {

    val bound: StateFlow<Boolean>
    val pin: StateFlow<String>
    val sessionLabel: StateFlow<String>
    val clients: StateFlow<List<ClientHandle>>
    val playback: StateFlow<PlaybackInfo>
    val advertise: StateFlow<AdvertiseState>
    val endpoint: StateFlow<String?>
    val fingerprint: StateFlow<String?>            // mirror the service (host TLS certificate)
    val hotspot: StateFlow<HotspotState>
    val thermalWarning: StateFlow<Boolean>
    val notificationsDenied: StateFlow<Boolean>
    val selectedUri: StateFlow<Uri?>
    val selectedName: StateFlow<String?>                 // display name of the selection
    val selectedSize: StateFlow<Long>                    // bytes, -1 unknown (file presentation)
    val selectedBitmap: StateFlow<Bitmap?>               // decoded photo or rendered current PDF page (≤2048 px)
    val mediaPage: StateFlow<Int>; val mediaPageCount: StateFlow<Int>   // mirror the service
    val playlist: StateFlow<List<SharedItem>>            // mirror the service
    val itemIndex: StateFlow<Int>                        // mirror the service
    val loop: StateFlow<Boolean>
    val loopPlaylist: StateFlow<Boolean>
    val slideshow: StateFlow<Boolean>
    val speed: StateFlow<Float>
    val recentVideos: StateFlow<List<RecentVideo>>       // last 10 shared items (any kind), newest first

    fun bind()
    fun unbind()
    fun onMediaPicked(uri: Uri, kind: String = "video")  // takePersistableUriPermission + single-item playlist (loads paused); recents
    fun onMediaPickedList(uris: List<Uri>)               // up to 50 items of mixed kinds -> service.setPlaylist; each kind derived
                                                         // from ContentResolver.getType, else the display-name extension, else "file"
    fun playRecent(recent: RecentVideo)                  // re-select an item from recentVideos (its recorded kind)
    fun showItem(index: Int); fun nextItem(); fun previousItem()   // playlist item for everyone
    fun showPage(page: Int); fun nextPage(); fun previousPage()   // PDF page for everyone
    fun startStreaming()                 // idempotent; does not reload media
    fun stopStreaming()
    fun startHotspot(); fun stopHotspot()   // delegate to the service
    fun play(); fun pause(); fun seekTo(positionMs: Long)
    fun setLoop(enabled: Boolean); fun setLoopPlaylist(enabled: Boolean)
    fun setSlideshow(enabled: Boolean)
    fun setSpeed(speed: Float)
}
```
`RecentVideo(uri: String, name: String, kind: String = "video")` lives in
`com.syncstream.ui.master` (persisted by `RecentVideosStore` in SharedPreferences). A timed item
is recorded the first time playback starts for it ("streaming actually starts"); a photo, PDF or
file is recorded when picked. Re-sharing promotes it to the front, capped at 10. The ViewModel
renders the host's own view of a picked PDF with `PdfRenderer` (one page at a time, under a
mutex, via `com.syncstream.core.renderPdfPage`) and re-renders whenever `mediaPage` changes,
including flips requested by guests.

### `HostPickScreen`
```kotlin
@Composable
fun HostPickScreen(viewModel: MasterViewModel, onVideoChosen: () -> Unit, onEndRoom: () -> Unit)
```
Pick-media step. The room is live as soon as the screen binds (the 4-digit room code is `pin`).
Shows recents (`VideoThumbnail` with the kind's icon) and a single **Add media** button that opens
one `OpenMultipleDocuments` picker accepting `*/*` (no storage permission); the host may select up
to 50 documents of mixed kinds in one go and each is presented by its own MIME type
(`MediaKinds.kindForMime`). Choosing anything calls `onVideoChosen`. The `RoomChip` opens `InviteSheet` (internal, it does not auto-open
here):
```kotlin
@Composable internal fun InviteSheet(endpoint: String?, pin: String, fingerprint: String?,
    guests: List<String>,
    playing: Boolean, hotspot: HotspotState,
    onCreateHotspot: () -> Unit, onStopHotspot: () -> Unit,
    onPlayForEveryone: () -> Unit, onEndRoom: () -> Unit, onDismiss: () -> Unit)
```
It shows the room code, join QR (`JoinQr`), the typed `host:port:pin` code, guest avatars,
**Play for everyone** and **End room**. The join QR embeds the master's TLS certificate
`fingerprint` (from `MasterViewModel.fingerprint`) so scanning guests pin its identity, and — when the hotspot is active — its credentials as
well so a guest can connect and join in one scan. It also offers **Create hotspot** (requesting
NEARBY_WIFI_DEVICES on Android 13+ or ACCESS_FINE_LOCATION on Android 12L and below), shows the
active hotspot's SSID/password, and copies the passphrase with
`ClipDescription.EXTRA_IS_SENSITIVE` so it is hidden from the clipboard overlay. Creating a hotspot while guests are connected asks for confirmation
because they will be disconnected from the previous network. Back shows an "End room?"
`ConfirmDialog`; the notification banner's End room also calls `onEndRoom`. The caller must stop
streaming in `onEndRoom` and pop to `home`.

### `MasterPlayerScreen`
```kotlin
@Composable
fun MasterPlayerScreen(viewModel: MasterViewModel, onBack: () -> Unit, onEndRoom: () -> Unit)
```
Full-screen player built on `PlayerOverlayScaffold`: `RoomChip` (opens the invite sheet, which also
auto-opens once on first composition while no guest has joined and nothing is playing),
`GuestAvatarRow`, `SeekBar`, `TransportControls` with `SpeedMenu` (0.5–2x), loop toggle and a
video-library button (which calls `onBack` to return to the picker). `onBack` returns to `HostPickScreen` without
stopping the room; `onEndRoom` ends it (the caller stops streaming and pops to `home`).
The video slot branches on `playback.kind`: video → preview surface; audio / file → icon + title
panel (a file also shows its size); image / pdf → `selectedBitmap` with pinch-zoom/pan (double-tap
resets). Non-timed kinds replace the transport with the title plus, for a PDF, `PageControls`;
their overlays never auto-hide.

## Package `com.syncstream.ui.client`

### `RoomTarget` and `RoomCodeMatcher`
```kotlin
data class RoomTarget(val host: String, val port: Int, val label: String,
    val fingerprint: String? = null)   // master's TLS cert fingerprint when known (QR / NSD)
enum class AttemptResult { Accepted, WrongCode, RoomFull, Unreachable }
sealed interface MatchResult { Joined(room), WrongCode, RoomFull(room), Unreachable(room), NoMatch, NoRooms }
object RoomCodeMatcher {
    suspend fun match(rooms: List<RoomTarget>, attempt: suspend (RoomTarget) -> AttemptResult): MatchResult
    fun classifyRejection(reason: String?): AttemptResult
}
```
Pure and unit-tested: tries the code against each room in order, first acceptor wins. With a
single room the specific failure is reported (`WrongCode`, `RoomFull(room)`, or `Unreachable(room)`
when the host couldn't be reached at all, so the code was never checked); several rooms with no
acceptor give `NoMatch`.

### `NearbyRoomsSection`
```kotlin
@Composable
fun NearbyRoomsSection(onJoin: (RoomTarget) -> Unit, modifier: Modifier = Modifier,
    viewModel: NearbyRoomsViewModel = viewModel())
```
Home's live "Rooms nearby" list (`RoomCard`s, `EmptyState` for none / discovery failed). Discovery
runs only while the screen is started (`LifecycleStartEffect`).

### `JoinCodeScreen`
```kotlin
@Composable
fun JoinCodeScreen(viewModel: ClientViewModel, room: RoomTarget?, onJoined: () -> Unit, onBack: () -> Unit)
```
`CodeSlots` + `NumericKeypad`. With `room` set the code is tried against that room only; with
`room == null` against every discovered room. Wrong code / room full / no match are shown inline.
"Trouble connecting?" opens the manual `host:port:pin` dialog (`JoinLink.parseCode`) which uses
`joinDirect`. `onBack` first calls `viewModel.cancelJoin()`.

### `ScanScreen`
```kotlin
@Composable
fun ScanScreen(viewModel: ClientViewModel, onJoined: () -> Unit, onBack: () -> Unit)
```
Full-screen zxing `DecoratedBarcodeView` scanner (`CAMERA` requested on entry; explains and offers
Back when there is no camera). A valid QR joins the room. If the QR carries the master's local-only
hotspot credentials, the screen first asks for NEARBY_WIFI_DEVICES (Android 13+) or
ACCESS_FINE_LOCATION (Android 10–12L), connects via `WifiNetworkSpecifier` (system approval
dialog), and joins once the network is available. Android 9 and below, a denied prompt, or a failed
connection show the SSID/password with a manual-connect message. It calls
`viewModel.joinWithHotspot` for that path and `viewModel.joinDirect` for a normal QR.

### `ClientViewModel`
```kotlin
// Composes SignalingClient + ClientPeerManager + ClockSync + SyncEngine + AudioReceiver and
// NsdDiscoverer. Uses AppContainer for the shared WebRtcCore (EglBase/factory). No service.
// One instance, scoped to the guestGraph nav entry, is shared by JoinCode / Scan / Watch.
class ClientViewModel(app: Application) : AndroidViewModel(app) {

    val discovered: StateFlow<List<DiscoveredService>>
    val discoveryState: StateFlow<DiscoveryState>
    val connection: StateFlow<ConnectionState>
    val peerState: StateFlow<PeerState>
    val playhead: StateFlow<PlayheadInfo>
    val muted: StateFlow<Boolean>             // DEFAULT true
    val latencyBadgeMs: StateFlow<Long>       // delta-sampled jitterBufferDelay + rtt/2, polled 2s
    val remoteVideoTrack: StateFlow<VideoTrack?>
    val eglContext: EglBase.Context           // shared EGL context for the watch SurfaceViewRenderer
    val joinStatus: StateFlow<JoinStatus>     // Idle | Trying | Done(MatchResult)
    val currentRoom: StateFlow<RoomTarget?>
    val hotspotJoin: StateFlow<HotspotJoinState>  // Idle | Connecting(ssid) | Failed(message) | Joined

    // Discrete presentations (playhead.mediaKind image / pdf / file), fetched from GET /media:
    val playlist: StateFlow<List<SharedItem>> // fetched from GET /playlist when playlistVersion changes
    val itemIndex: StateFlow<Int>             // mirrors playhead.itemIndex
    val sharedBitmap: StateFlow<Bitmap?>      // decoded photo or rendered current PDF page
    val mediaDownloading: StateFlow<Boolean>
    val mediaProgress: StateFlow<Float>       // 0..1 while downloading; -1 when the size is unknown
    val mediaDownloadError: StateFlow<MediaDownloadError?>  // non-null when download failed & halted for user retry
    val sharedFile: StateFlow<File?>          // the received file (kind "file"), null until complete
    val saveState: StateFlow<SaveState>       // Idle | Saving | Saved(name) | Failed

    fun startDiscovery(); fun stopDiscovery()
    fun joinWithCode(code: String, rooms: List<RoomTarget>)   // RoomCodeMatcher over the rooms
    fun joinDirect(room: RoomTarget, pin: String)             // QR / host:port:pin, PIN known
    fun joinWithHotspot(info: JoinInfo)      // connect to the QR's hotspot, then joinDirect
    fun clearHotspotJoin(); fun cancelHotspotJoin()
    fun cancelJoin(); fun resetJoinStatus()
    fun connect(host: String, port: Int, pin: String, previousSessionId: String? = null)
    fun disconnect()
    fun setMuted(muted: Boolean)
    fun play(); fun pause(); fun seekTo(positionMs: Long)   // PlayReq/PauseReq/SeekReq to the host
    fun setSpeed(speed: Float)
    fun showPage(page: Int); fun nextPage(); fun previousPage()   // PageReq to the host
    fun showItem(index: Int); fun nextItem(); fun previousItem()  // ItemReq to the host
    fun saveSharedFile()                      // API 29+: MediaStore.Downloads insert (no permission)
    fun saveSharedFileTo(target: Uri)         // < 29: copy into a SAF-created document
    fun retryMediaDownload()                  // manually re-attempt failed discrete item download
}
```
The session holds a `MulticastLock` during `connect` so the master's `.local` host ICE candidates
resolve. Latency badge = delta-sampled `(ΔjitterBufferDelay / ΔjitterBufferEmittedCount)` from
`pc.getStats` inbound-rtp + `rtt/2`, polled every 2s. `onCleared` tears the connection down.
A hotspot-backed join uses the internal `HotspotConnector` (`WifiNetworkSpecifier`, API 29+),
keeps the process bound to the hotspot for the session, and is released by `disconnect()` /
`onCleared`. Normal reconnects release any stale hotspot binding first.
A new `playhead.mediaId` of a discrete kind downloads the payload into `cacheDir/shared_<id>`
(cached per id; resumable) and then decodes the photo, opens a `PdfRenderer` over the copy (pages
rendered on `mediaPage` changes), or exposes the file. Switching back to timed media clears all of
it.

```kotlin
sealed interface HotspotJoinState {
    data object Idle : HotspotJoinState
    data class Connecting(val ssid: String) : HotspotJoinState
    data class Failed(val message: String) : HotspotJoinState
    data object Joined : HotspotJoinState
}
```

### `ClientScreen`
```kotlin
@Composable
fun ClientScreen(viewModel: ClientViewModel, onLeave: () -> Unit)
```
The guest watch screen on `PlayerOverlayScaffold`: renders `remoteVideoTrack` into a
`SurfaceViewRenderer` (init once with shared `EglBase.eglBaseContext`; `DisposableEffect` removes
the sink THEN releases the renderer). Shows the room name, a **Synced** `StatusPill`, a sound
toggle (default muted), connection/ended overlays and auto-hiding transport controls (play/pause,
`SeekBar`, +/-10s, `SpeedMenu`); everyone can control playback. Keeps the screen awake while
`playhead.playing` or a discrete item is shown. The back arrow disconnects, then calls `onLeave`.
Branches on `playhead.mediaKind`: audio → "now playing" panel with the transport; image / pdf →
`sharedBitmap` with pinch-zoom/pan (and `PageControls` for a PDF — turning the page turns it for
everyone); file → name, size and transfer progress, then **Save to device**. While a payload is
downloading the centre shows a determinate progress bar when the host sent the size.

---

## Shared type sources (already defined — import, don't redeclare)

- `PeerState` -> `com.syncstream.core` (moved from `signaling` during modularization to keep `:webrtc` off Ktor)
- `JoinLink`/`JoinInfo` -> `com.syncstream.core`
- `ClientHandle` -> `com.syncstream.signaling.ClientRegistry`
- `AdvertiseState`, `DiscoveredService`, `DiscoveryState` -> `com.syncstream.discovery`
- `ConnectionState` -> `com.syncstream.signaling.SignalingClient`
- `PlaybackInfo` -> `com.syncstream.player.MasterPlayerController`
- `PlayheadInfo` -> `com.syncstream.sync.SyncEngine`
- `SignalMessage`/`SignalJson` -> `com.syncstream.signaling`
- `SyncMessage`/`SyncJson` -> `com.syncstream.sync`
- `RtcConfigs` -> `com.syncstream.webrtc`
- `SyncStreamTheme` -> `com.syncstream.ui.theme`
- `appContainer` extension + `AppContainer` -> `com.syncstream`
```
```
