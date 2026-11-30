# SyncStream Pre-Release Ticket Backlog

Generated from the competitor-findings implementation review (`docs/wifi-sharing-competitor-findings.md`). Ready to track locally or import into Jira/ClickUp via [`docs/pre-release-tickets.csv`](pre-release-tickets.csv).

---

## Epic 1: Device Discovery & Pairing (P0)

### SYNC-1 · [Bug] [P0] Prevent silent hangs on direct QR, hotspot, and manual joins
- **Files:** `feature-client/src/main/java/com/syncstream/ui/client/ScanScreen.kt`, `JoinCodeScreen.kt`, `ClientViewModel.kt`, `ClientScreen.kt`, `signaling/src/main/java/com/syncstream/signaling/SignalingClient.kt`
- **Problem:** `JoinCodeScreen` (`ManualConnectDialog`), `ScanScreen`, and `ClientViewModel.joinWithHotspot` navigate to `ClientScreen` *before* the WebSocket handshake succeeds. If the host is unreachable (client isolation, wrong subnet, firewall, or closed room), `ClientScreen` sits indefinitely on `"Connecting to <label>…"` with no timeout, no stage-specific error, and no action button on the center card.
- **Acceptance Criteria:**
  - Add a connection timeout (e.g., 8–10 s) on initial dial before/on Watch.
  - Show a stage-specific error card with **Retry**, **Manual connect (`host:port:pin`)**, and **Back to home** actions when unreachable.
  - Only mark `HotspotJoinState.Joined` (or leave Scan) once the WebSocket `Welcome` succeeds or hand off cleanly with an explicit cancel/error state.

### SYNC-2 · [Story] [P0] Surface stage-specific NSD, Wi-Fi, and AP-isolation diagnostics
- **Files:** `discovery/src/main/java/com/syncstream/discovery/NsdDiscoverer.kt`, `feature-client/src/main/java/com/syncstream/ui/client/NearbyRoomsSection.kt`, `RoomCodeMatcher.kt`, `JoinCodeScreen.kt`, `ScanScreen.kt`
- **Problem:** `NsdDiscoverer` logs `"Check AP isolation"` to Logcat only without exposing it in `DiscoveryState`. `RoomCodeMatcher` collapses mixed multi-room failures into `"No room with that code nearby"` even if rooms were `Unreachable`. `ScanScreen` silently calls `onBack()` on camera permission denial, and `NearbyRoomsSection` gives no feedback when Wi-Fi is off.
- **Acceptance Criteria:**
  - Expose resolve exhaustion / AP-isolation hints through `DiscoveryState` and surface a clear next action in `NearbyRoomsSection`.
  - Distinguish `"Rooms found, none reachable (check Wi-Fi / AP isolation)"` vs. `"Wrong code"` in `RoomCodeMatcher`.
  - Show a Wi-Fi-off / cellular-only warning when the device has no Wi-Fi/LAN interface.
  - Show a rationale + App Settings deep-link when camera permission is denied in `ScanScreen`.

### SYNC-3 · [Bug] [P1] Harden SoftAP endpoint selection and port fallback handling
- **Files:** `feature-master/src/main/java/com/syncstream/service/MasterStreamingService.kt`, `signaling/src/main/java/com/syncstream/signaling/SignalingServer.kt`
- **Problem:** `MasterStreamingService.localEndpoint` takes the first site-local IPv4 interface when not hosting a hotspot (can pick VPN/tunnel interfaces) and waits a fixed `1,200 ms` delay for SoftAP IP assignment without retry.
- **Acceptance Criteria:**
  - Exclude VPN/tunnel interfaces (`tun*`, `ppp*`, etc.) when selecting the LAN IPv4 endpoint.
  - Poll/retry SoftAP IPv4 discovery (e.g., up to 5 s with short backoff) instead of a single `1,200 ms` delay.
  - Surface a warning or update QR/manual code cleanly if `SignalingServer` falls back from port `31415` to an ephemeral port.

---

## Epic 2: Interrupted-Transfer Recovery & Reconnection (P1)

### SYNC-4 · [Bug] [P0] Fix 1 Hz download retry loop, HTTP 416 `.part` wedge, and missing retry UI
- **Files:** `feature-client/src/main/java/com/syncstream/ui/client/ClientViewModel.kt`, `ClientScreen.kt`, `signaling/src/main/java/com/syncstream/signaling/SignalingClient.kt`
- **Problem:** When `downloadMedia` fails, `ClientViewModel.onPlayheadMediaUpdated` resets `loadedMediaId = null`, causing every 1 Hz `State` heartbeat to re-trigger the download indefinitely without backoff or error UI. If a `.part` file triggers HTTP `416`, `SignalingClient.downloadMedia` returns `false` without deleting `.part`, wedging resume permanently. `ClientScreen` shows `"Waiting…"` with no failure state or Retry button.
- **Acceptance Criteria:**
  - Stop re-triggering failed downloads on every 1 Hz heartbeat; use bounded backoff for transient errors and halt on permanent errors (`403`/`404`/disk full).
  - On HTTP `416` (or `200` full restart), delete stale `.part` before retrying.
  - Add explicit download failure state and a **Retry** button in `ClientScreen`.

### SYNC-5 · [Story] [P1] Add SHA-256 integrity checks, collision-safe IDs, and pre-download storage checks
- **Files:** `core/src/main/java/com/syncstream/core/SharedItem.kt`, `feature-master/src/main/java/com/syncstream/service/MasterStreamingService.kt`, `feature-client/src/main/java/com/syncstream/ui/client/ClientViewModel.kt`
- **Problem:** `SharedItem` has no integrity digest, IDs use 32-bit `uri.hashCode() + "_" + idx`, and `ClientViewModel` treats any non-empty `shared_<id>` as valid. There is no free-space check before writing to `cacheDir` or `Downloads`, and repeated saves create duplicate `file (1).ext` copies.
- **Acceptance Criteria:**
  - Include a content digest/ETag (e.g., SHA-256 or size+mtime) and verify downloaded files before renaming `.part` to final cache file.
  - Check available space (`StatFs`) against `mediaSize` before downloading and before saving to Downloads; show `"Not enough storage"` on shortfall.
  - Track saved status per item ID in the session (and optionally offer an **Open** action after saving).

### SYNC-6 · [Bug] [P1] Surface WebRTC `PeerState.FAILED`/`DISCONNECTED` in `ClientScreen` reconnect UI
- **Files:** `feature-client/src/main/java/com/syncstream/ui/client/ClientScreen.kt`, `webrtc/src/main/java/com/syncstream/webrtc/ClientPeerManager.kt`
- **Problem:** `ClientScreen` only shows `"Reconnecting…"` when WebSocket `connection` is not `Connected`, ignoring `PeerState.FAILED`. `ClientPeerManager` does not handle `PeerConnectionState.DISCONNECTED`.
- **Acceptance Criteria:**
  - Surface `PeerConnectionState.DISCONNECTED` / `FAILED` as a reconnecting state in `ClientScreen` so guests never get stuck on a frozen frame with a healthy pill.
  - Trigger/coordinate ICE recovery cleanly when WebRTC drops while signaling remains open.

---

## Epic 3: Local-Network Privacy & Auth Boundary (P0)

### SYNC-7 · [Story] [P0] Encrypt LAN `/media` & `/playlist` traffic (DTLS DataChannel or local TLS)
- **Files:** `app/src/main/AndroidManifest.xml`, `signaling/src/main/java/com/syncstream/signaling/SignalingServer.kt`, `SignalingClient.kt`
- **Problem:** `SignalingServer` serves `/ws`, `/media`, and `/playlist` over plaintext `ws://` / `http://` with global `android:usesCleartextTraffic="true"`. Same-LAN peers on untrusted Wi-Fi can intercept PINs, session IDs, filenames, photos, PDFs, and shared files.
- **Acceptance Criteria:**
  - Either move `/media` + `/playlist` transfers onto a DTLS-encrypted WebRTC DataChannel or enable local TLS with ephemeral cert fingerprint pinned in `JoinLink`.
  - Remove global `usesCleartextTraffic="true"` (or restrict strictly to private/SoftAP ranges via `network_security_config.xml` if HTTP remains for legacy fallback).

### SYNC-8 · [Story] [P0] Rate-limit 4-digit PIN auth, stop leaking secrets in URLs/logs, and add host guest-kick
- **Files:** `signaling/src/main/java/com/syncstream/signaling/SignalingServer.kt`, `SignalingClient.kt`, `feature-master/src/main/java/com/syncstream/service/MasterStreamingService.kt`, `InviteSheet.kt`, `app/proguard-rules.pro`
- **Problem:** 4-digit PIN (10,000 values) has no brute-force rate limiting; `SignalingClient` sends `pin` and `sessionId` in HTTP query params; `MasterStreamingService` shows the PIN in the ongoing notification; release builds retain `Log.i`/`Log.d` of IPs/session IDs; `InviteSheet` copies hotspot password without `ClipDescription.EXTRA_IS_SENSITIVE`; hosts cannot kick an unwanted guest.
- **Acceptance Criteria:**
  - Add per-IP rate limiting/lockout on failed PIN attempts in `SignalingServer`.
  - Move auth tokens out of URL query strings into headers or authenticated session tokens.
  - Mark notification `VISIBILITY_PRIVATE` (omit raw PIN from lock-screen public view) and set `EXTRA_IS_SENSITIVE` on copied hotspot passphrases.
  - Strip `Log.d`/`Log.i` via R8 (`-assumenosideeffects`) in release builds.
  - Add a kick/remove guest action in `InviteSheet`.

### SYNC-9 · [Task] [P0] Align privacy policy & Play Store copy with the verified LAN threat model
- **Files:** `docs/privacy-policy.md`, `docs/google-play-release.md`
- **Problem:** Store copy and privacy policy must accurately reflect what is encrypted (WebRTC DTLS-SRTP, WPA2/WPA3 hotspot) vs. plaintext (if HTTP/WS remains on shared Wi-Fi) without making blanket `"encrypted"` claims.
- **Acceptance Criteria:**
  - Document exact encryption and local-network boundaries per mode in `docs/privacy-policy.md` and `docs/google-play-release.md`.
  - Verify Data Safety and permission declarations match the final release build.

---

## Epic 4: Synchronized Viewing & Room Experience (P1)

### SYNC-10 · [Bug] [P1] Clock-align `AudioReceiver` playout and verify non-1x speed audio sync
- **Files:** `sync/src/main/java/com/syncstream/sync/AudioReceiver.kt`, `player/src/main/java/com/syncstream/player/MasterPlayerController.kt`, `PcmTapProcessor.kt`
- **Problem:** `AudioReceiver` ignores `masterClockMs` (`@Suppress("UNUSED_VARIABLE")`) and never reads `ClockSync.offsetMs`, pacing audio solely with a ~60–80 ms ring buffer independent of video jitter buffer delay and playback speed (`0.5x–2x`).
- **Acceptance Criteria:**
  - Use `masterClockMs` and `ClockSync.offsetMs` (aligned with video jitter buffer latency) to adjust/drift-correct audio playout.
  - Verify `PcmTapProcessor` placement vs. ExoPlayer's `SonicAudioProcessor` so `0.5x–2x` playback speeds stay pitch/tempo-synced with video.

### SYNC-11 · [Bug] [P1] Preserve playback `speed` in `SyncEngine.synthesizeState` and add host-only control lock
- **Files:** `sync/src/main/java/com/syncstream/sync/SyncEngine.kt`, `feature-master/src/main/java/com/syncstream/service/MasterStreamingService.kt`, `MasterPlayerScreen.kt`, `feature-client/src/main/java/com/syncstream/ui/client/ClientScreen.kt`
- **Problem:** `SyncEngine.synthesizeState` omits `speed = prev?.speed ?: 1f`, resetting speed to `1f` on `Play`/`Pause`/`Seek` until the next 1 Hz heartbeat. Any guest can also pause/seek/switch items for everyone with no host-lock option.
- **Acceptance Criteria:**
  - Carry `prev?.speed ?: 1f` in `SyncEngine.synthesizeState`.
  - Add an optional `"Host-only controls"` toggle on the master that ignores guest control requests and disables guest transport/page buttons.

### SYNC-12 · [Story] [P2] Surface per-guest connection & sync health on host player
- **Files:** `feature-master/src/main/java/com/syncstream/ui/master/MasterPlayerScreen.kt`, `InviteSheet.kt`
- **Problem:** Host UI only lists guest names (`GuestAvatarRow`), giving no visibility into whether a guest is reconnecting, stalled, or still downloading a shared photo/PDF/file.
- **Acceptance Criteria:**
  - Show per-guest connection state (`Connected` / `Reconnecting` / `Failed`) in `InviteSheet`.

---

## Epic 5: Real-Device QA & Play Store Release Readiness (P0/P1)

### SYNC-13 · [Task] [P0] Real-device QA: Discovery, QR, Hotspot & Android TV matrix
- **Scope:** Test NSD, 4-digit PIN, QR scan, `HotspotController`/`HotspotConnector`, and Android TV `host:port:pin` across Android 8–16 devices (`tablet`, `realme`, Android TV, and a router with AP/client isolation enabled) using the release APK (`assembleRelease`).
- **Acceptance Criteria:** Measure time-to-first-success and verify every failure mode surfaces the intended stage and recovery action.

### SYNC-14 · [Task] [P1] Real-device QA: Large file transfer recovery, backgrounding & low-storage stress test
- **Scope:** Test >500 MB file and mixed playlist transfers across Wi-Fi toggles, app backgrounding, process kill, and low-storage conditions.
- **Acceptance Criteria:** Confirm HTTP `206` resume speed on SAF streams, SHA-256 verification, zero duplicate/corrupt files, and clean error/retry UX.

### SYNC-15 · [Task] [P1] Real-device QA: 1 host + 4 concurrent guests watch-party & thermal test
- **Scope:** Test max documented capacity (4 simultaneous guests) with release APK across video, audio, photo slideshow, PDF page-sync, and file handoff; monitor thermal downscaling (`960×540@24`) and hardware encoder slots.
- **Acceptance Criteria:** Document tested devices/network conditions, A/V drift, reconnect success rate, and guest comprehension for store-listing claims.
