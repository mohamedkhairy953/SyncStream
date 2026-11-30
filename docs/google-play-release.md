# Google Play release guide

## Artifacts

- **AAB (upload this):** `app/build/outputs/bundle/release/app-release.aab`
- **Release APK (device testing):** `app/build/outputs/apk/release/app-release.apk`
- **Deobfuscation file:** `app/build/outputs/mapping/release/mapping.txt`
- **Upload key:** `app/syncstream-release.keystore` + `keystore.properties` (both gitignored)
- **Store assets:** `docs/store/` (512×512 32-bit icon, feature graphic, TV banner)
- `versionCode 1`, `versionName 1.0.0` in `app/build.gradle.kts`; target SDK 36.

## Before uploading

1. Build the signed bundle: `./gradlew :app:bundleRelease` (the release build also produces
   `mapping.txt`).
2. Install the release APK on two devices and verify host/guest joining, playback and the
   hotspot. Do not rely on debug builds for this check.
3. Back up the upload keystore and `keystore.properties`. Losing the upload key before Play App
   Signing is enrolled blocks future updates. Never commit either file.
4. Host `docs/privacy-policy.md` at a public HTTPS URL and replace its contact placeholder.
   The published copy is at **https://mohamedkhairy953.github.io/syncstream-privacy/**.
5. Confirm the application ID `com.khairy.syncstream` is still the one you want; it is permanent
   after the first upload. Check the app name "SyncStream" in Play Console.
6. Public support/contact email: **mohamedsallam953@gmail.com**.

## Play Console submission

1. **Create app:** name SyncStream, default language, app (free), package `com.khairy.syncstream`.
2. **Store listing:** use the copy below; upload `docs/store/icon-512.png`,
   `docs/store/feature-graphic-1024x500.png`, and at least two phone screenshots (more for
   tablets/TV if offered). Category: Video Players & Editors. Add a contact email.
3. **App access:** all functionality is available without login.
4. **Ads:** no ads.
5. **Content rating:** complete the questionnaire. The app displays user-selected local media
   and has no online UGC/social feed; rate accordingly.
6. **Target audience:** choose the appropriate age group (13+ is a reasonable default). The app
   has no ads or social features.
7. **News / health / financial / government declarations:** none.
8. **Data safety:** no data collected or shared with the developer or third parties; no ads,
   analytics or accounts. Camera, nearby Wi-Fi/location (for the hotspot) and local-network
   access are used on-device only. User-initiated media transfer happens only between the user's
   own devices on their LAN.
9. **Permissions declarations:**
   - **Camera:** QR scanning only.
   - **Nearby Wi-Fi devices:** create/join the local-only room hotspot.
   - **Location (maxSdkVersion 32):** required by Android for the local-only hotspot on
     Android 12L and below; SyncStream does not access location data.
   - **Foreground service (mediaPlayback):** local synchronized playback/streaming; started by
     the host and stoppable from the notification or **End room**.
10. **Upload:** internal testing → add testers → install from Play and run a smoke test. Upload
    `mapping.txt` for deobfuscation. The pre-launch report cannot test two-device LAN sync, so
    repeat that test manually.
11. **Production:** promote the tested release (or use a staged rollout), complete the review,
    and monitor vitals.

> **New personal developer accounts:** accounts created after 13 November 2023 must run a closed
> test with at least 12 testers for 14 continuous days before production access can be requested.
> Start that closed test as early as possible. Play's pre-launch report cannot exercise two-device
> LAN sync, so the manual device test below is still required.

## Release notes ("What's new")

```
First release: synchronized video, music, photos, PDFs and file sharing over your local Wi-Fi.
Host or join a room with a code or QR, create a local-only hotspot when devices are not on the
same network, and control playback from any device.
```

## Export compliance

All device-to-device transport is encrypted: signaling and media/file transfer run over TLS
(`wss://` / `https://`) with the host's self-signed certificate pinned via the join QR and the
NSD record, and WebRTC media/data channels use standard DTLS-SRTP. In Play Console's
encryption/export questionnaire, answer that the app uses encryption and that it qualifies for
the standard exemption (mass-market/authentication encryption). The TLS/DTLS endpoints are
LAN-only and are not internet-facing services. Note: manual `host:port:code` joins trust the
host's certificate on first use per session (documented in the privacy policy).

## Store listing copy

**Short description (<= 80 chars)**

```
Sync video, music, photos and files across phones on your local Wi-Fi.
```

**Full description**

```
Turn nearby phones and tablets into a synchronized watch party — without the internet, accounts
or cloud.

SyncStream streams media from one host device to up to four guests over your local Wi-Fi and keeps
every screen aligned. The same room can also present photos, PDFs (page-synced) and arbitrary
files, with a mixed playlist of up to 50 items.

FEATURES
• Sync video and music playback to every guest
• Share photos, PDFs and files at original quality
• Mixed playlists, auto-advance, loop and photo slideshow
• Everyone can play, pause, seek and switch items for the room
• Join with a 4-digit room code, QR code or host:port:code fallback
• Host your own local-only hotspot when devices are not on the same Wi-Fi
• Works on phones, tablets and Android TV as a guest
• No ads, no accounts, no analytics

HOW IT WORKS
1. Tap “Host a room” and add media.
2. Guests join with the room code or QR.
3. Play — every device stays frame-aligned on the local network.

Everything stays on your LAN. The app requires camera access only for QR scanning, nearby-device
or location access only for the optional hotspot, and a foreground notification while hosting.
```

**Category:** Video Players & Editors

**Tags:** video player, watch party, local network, LAN streaming, screen sharing

## Data safety answers

- Collects or shares data: **No**
- Ads: **No**
- Analytics: **No**
- Accounts: **No**
- Data deletion: not applicable; there are no accounts or server-side records. Local app data is
  removed by clearing storage or uninstalling.

## Screenshots

Needed before publishing (16:9 or 9:16, 320–3840 px):

- Phone: Home, host picker, invite sheet with QR, guest watch screen.
- Tablet: Home and invite sheet.
- TV (only if offering TV): TV launcher banner is in the manifest
  (`android:banner="@drawable/tv_banner"`); a TV screenshot is still required. If you do not have
  one, limit distribution to phones/tablets in Play Console for the first release.

Raw device captures can be used as a starting point; retake them without debug/test labels.

## TV

The manifest keeps `LEANBACK_LAUNCHER` and a 320x180 banner, so TV clients can use the app as a
guest. Play treats TV as an additional device type; add a TV screenshot if you want TV
distribution, otherwise restrict the release's device catalog to phones/tablets.

## Future target SDK

Android 17 (target 37+) enforces the new `ACCESS_LOCAL_NETWORK` runtime permission for LAN
access. The app currently targets 36, where local access is implicit through INTERNET. Before
raising targetSdk to 37, add the permission and a contextual runtime request for the room/hotspot
flow.
