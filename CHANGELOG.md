# Changelog

All notable changes to the Zapp Android TV app. Versions before 1.0 were test builds, not public releases.
Each version needs a Zapp server of the same period; newer TV features stay off on older servers.

## 1.1 (2026-12-15)
Needs a Zapp server with the TV app update feature (1.1) for the new update path; older servers: no change.

**Features**
- Update the TV app from Zapp: when an update is asked for in Zapp Settings (or you press *Update to Zapp TV x*
  in the TV app settings), the app downloads the new APK from your own Zapp server (https hostname only, device
  token) and hands it to Android's installer. Android shows its usual confirm screen.
- Waits while anything plays: the update starts only when nothing has played for 10 s.
- The TV app settings show *x available from your Zapp server* and an update button when the server has a newer APK.

**Security**
- The download is checked before install: exact size and sha256 as the server announced, same package name,
  higher version code (the one announced) and the same signing certificate as the installed app. Any mismatch
  stops the update; the file is deleted.
- Progress is reported to the server (downloading, verifying, awaiting confirm, installed, failed).

**Notes and limits**
- Android asks once to allow Zapp to install apps ("Install unknown apps"; on Fire TV: "Apps from Unknown
  Sources" in Developer options). The app explains this and opens the right settings screen.
- The GitHub update notice stays (opt-in) but keeps quiet when the Zapp server offers a newer APK.
- A failed or declined automatic update of the same version is not tried again on its own for 6 hours.
- Release assets: `zapp-tv-1.1.apk`, `zapp-tv-1.1.apk.sha256` and `zapp-tv-1.1.json` (version info, so a Zapp
  server can fetch the APK from GitHub on its own).

## 1.0 (2026-12-14)
First public release. Needs Zapp server 1.0 (`brxdy22/zapp:1.0`).
Same app as 1.0-rc1, tested on Android TV and Fire TV.

**Highlights**
- WebView shell around the Zapp web app with the TV remote layout; pairing by QR code from the server.
- Native live TV and VOD player (Media3) as the main player, with the web player as fallback.
- Fast channel change, picture shape choices, audio and HDR handling, auto frame rate.
- Home screen rows from the server (live now / next, favourites).
- Opt-in update notice (Settings, off by default): one check a day against this repo's releases.

### 1.0-rc1 (2026-12-14)
Release candidate for 1.0.

**Improvements**
- Settings: the server address example is now `https://zapp.example.com` and a new address starts with `https://`,
  to match the hostname-over-https rule.
- Update check: a release candidate is told when the final release (or anything later) is on GitHub.
  Pre-release tags on GitHub still never show a notice.

## 0.9.x: native live TV (2026-12)

### 0.9.6 (2026-12-12)
**Performance**
- Faster channel change on the native player: switching from one live channel to another keeps the video and
  audio decoders when the format stays the same, instead of rebuilding them.
- Live channels start after 0.5 s of buffer (was 0.75 s); VOD unchanged.
- A live channel that fails to load at start is retried quickly (up to 5 times) before an error shows.

**Improvements**
- Start timing per channel change in the logs (`adb logcat -s ZappZap`, times only).

### 0.9.5 (2026-12-12)
**Features**
- Home rows v2: one launcher row per server home row (for example live now), next to Zapp favourites. Live cards
  show now / next with start and end times in the TV's 12 h / 24 h format and can open straight into full screen.
- Rows refresh around programme changes, not only every 15 minutes. Rows that the server no longer sends are
  removed.

**Notes and limits**
- Home rows need the Zapp https hostname (not http, an IP address or `localhost`).

### 0.9.4 (2026-12-07)
**Features**
- Picture shape on the native player: fit, fill, stretch, zoom, 16:9 and 4:3, the same choices as the web player.

**Improvements**
- Small audio trouble log (underruns, audio sink errors) for diagnosis, without addresses or messages
  (`ZappAudio`).

### 0.9.3 (2026-12-04)
**Fixes**
- The native player turns itself off after 3 failures in 24 h only for real engine or device faults. Stream,
  network and server errors no longer count; they still fall back to the web player for that channel.

### 0.9.2 (2026-12-04)
**Fixes**
- A live stream that stops moving is caught after 15 s and jumps back to the live point; if it sticks again within
  a minute the player reports it and falls back.
- Live seeking stops at the live point instead of past it.
- Live never starts with an empty buffer.
- A flapping buffer state counts as one stall, not hundreds.

### 0.9.1 (2026-12-04)
**Improvements**
- adb test helper for automated checks of the player and focus (only `adb shell` may use it).

### 0.9.0 (2026-12-04)
**Features**
- Live TV in the native player, full screen: buffer sized for live, live point and seek window, back to live,
  frame-rate match on live with the measured frame rate.

**Fixes**
- Recovers by itself when it falls behind the live window or the stream changes codec.

## 0.8.x: native Media3 player (2026-12)

### 0.8.5 (2026-12-03)
**Improvements**
- Reports what the TV really shows (Dolby Vision, HDR10, HLG, SDR or tone mapped) to the player info.

### 0.8.4 (2026-12-02)
**Features**
- Frame-rate match (native player): switches the TV to the film's frame rate at the same resolution. Setting
  Off / VOD only (default) / VOD + live.

### 0.8.3 (2026-12-02)
**Features**
- Night mode and A/V delay in the native player.
- Setting *Audio passthrough*: Auto (default) or Off (decode). Night mode and A/V delay switch to decoded sound
  when the TV can decode the codec.

### 0.8.2 (2026-12-02)
**Improvements**
- Native is now the main player (default when never chosen). Settings: *Native (recommended)* / *Web*.
- Buffer size by device memory (smaller on low-memory sticks).
- Stall statistics for diagnosis.

### 0.8.1 (2026-12-02)
**Features**
- Native player: audio and subtitle track choice, styled subtitles (text and bitmap), resume point saved when the
  app goes to the background.

### 0.8.0 (2026-12-02)
**Features**
- Native Media3 player under the WebView, per-device setting *Player: Web / Native (beta)*, off by default.

## 0.7.x: release signing and power (2026-11 to 2026-12)

### 0.7.3 (2026-12-02)
**Improvements**
- Device capability probe (decoders, HDR, passthrough) for the server, read once and cached.

### 0.7.2 (2026-12-02)
**Notes and limits**
- Build toolchain update (compileSdk 36) for Media3. No change in behaviour.

### 0.7.1 (2026-11-27)
**Improvements**
- The screen stays on only while something plays; when idle the TV sleeps as usual. Older servers keep the old
  always-on behaviour.

### 0.7.0 (2026-11-22)
**Improvements**
- Release builds are signed with an external release key (v2 + v3 signatures). Release builds stop with a clear
  error without the key. Build writes `dist/zapp-tv-<version>.apk`.

## 0.6.0 (2026-11-19): hardening
**Features**
- First-run setup and in-app *TV app settings* (server address, opt-in update notice).
- "No connection" / server error screen; OK retries.

**Improvements**
- The WebView stays on the Zapp server; other web links open outside the app, anything else is blocked.
- A server address passed from outside (adb or another app) is used only after you confirm it on the TV.
- WebView debugging only in debug builds.
- The app sends its version to the server (shown in Settings > Devices).

## 0.5.0 (2026-11-19)
**Features**
- Remote media keys (Play/Pause, Fast forward, Rewind, Next, Previous) work in Zapp.

## 0.4.x: launcher rows (2026-11-18)

### 0.4.1
**Improvements**
- Zapp text logo as launcher icon (adaptive icon) and new banner.

### 0.4.0
**Features**
- Launcher rows: Watch Next (Continue watching) and Zapp favourites.
- Open a film or episode in another player app installed on the TV.

## 0.3.x: TV mode (2026-11-15 to 2026-11-16)

### 0.3.4
**Fixes**
- Launcher icon and banner show on older Fire TV devices.

### 0.3.3
**Fixes**
- Recovers after TV sleep: a lost WebView renderer reloads the app instead of closing it; a failed page load retries
  when you come back.

### 0.3.2
**Features**
- Hold Back (about half a second) for a menu (exit Zapp); short Back goes one step back, one step per press.

### 0.3.1
**Fixes**
- Black video on Fire TV.

### 0.3.0
**Features**
- Back key handled by the web app first (TV mode with D-pad navigation on the server).

## 0.2.0 (2026-11-15): pairing
**Features**
- Sign in by pairing: code and QR code on the TV, approve in Zapp > Settings > Devices. The device token is stored
  encrypted. No password on the TV.
- Zapp logo icon and banner.

## 0.1.0 (2026-11-15): first build
**Features**
- Full-screen WebView for the Zapp web app, D-pad Back, Android TV launcher entry.
