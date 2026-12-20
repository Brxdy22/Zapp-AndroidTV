# Changelog

All notable changes to the Zapp Android TV app. Versions before 1.0 were test builds, not public releases.
Each version needs a Zapp server of the same period; newer TV features stay off on older servers.

## 1.5.1 (2026-12-20)
- Live: a second stuck stream within 60 s gets one more restart from the live point before an error shows.
- Live: after a stall the buffer and live offset grow (cap 6 s on 1.3 GB devices, 12 s on 1.7 GB+), then shrink after 3 stable minutes. Start stays fast.
- Errors: server `provider_down` / `try_another` answers pass the server message to the page (`msg`, `ask`); never counted toward the 3-in-24 h native auto-off. versionCode 39.

## 1.5 (2026-12-18)
Native player bridge version (`npVer`) 10. Player, passthrough, frame-rate match and subtitle look from Zapp need
Zapp server 1.3+; with an older server the TV keeps its last local choices. versionCode 38.

**Changes**
- Settings from Zapp: `/api/device/me` `tv_config` (engine, passthrough, frame-rate match) is cached every 5
  minutes and used by the native player; each native `open` may also carry `pt`, `afr` and `sub` (size s / m / l /
  xl, box on/off). Order: the open's value, then the server config, then the old local choice. No `tv_config` (old
  server) clears the cache.
- Subtitle look: size 0.8 / 1 / 1.25 / 1.5 x the default, and a 60 % box or no box with a black outline.
- Native auto-off: 3 engine or device faults in 24 hours turn Native off only until those faults are 24 hours old
  (was permanent until chosen again). Player Native / Web set in Zapp wins.
- Warm player: `{"cmd":"warm"}` (and 3 s after the Zapp page loads, when native is on) builds the player views and
  ExoPlayer early without media, so the first picture comes sooner. Skipped on Fire TV, low-RAM devices, low memory
  or under 400 MB free; an idle warm player is dropped when Android asks for memory.
- Zap stats: the native `stats` event adds `live` and `zap` timings (playlist, segment, video init, ready) for the
  server's first-picture metric.
- Slim settings: the TV app settings dialog is now **Server & pairing** (server address + Unpair this TV, asks
  first; Zapp is told in the background). Player, passthrough and frame-rate match radios are gone (set in Zapp).
- Hold-Back menu: Exit Zapp, Reload (error = retry, pairing = fresh code, page = reload), Cancel; Server & pairing
  only when no Zapp page is loaded.
- Removed the old 1.0 update clean-up code.

## 1.4 (2026-12-18)
Native player bridge version (`npVer`) 9. Needs a Zapp web build that sends `rect` only to npVer 9+; older web
builds never send it and play full screen as before.

**Changes**
- Real `rect`: the native picture moves / shrinks into the web mini player box and grows back to full screen
  without stopping, re-preparing or restarting playback (same player, same surface, resized only). Audio,
  subtitles, frame-rate match and the TV display mode stay as they are; no display-mode restore on a rect change.
- Command: `{"cmd":"rect","x","y","w","h","vw","vh"}`. x / y / w / h = the box in the page's CSS px
  (getBoundingClientRect, viewport space); vw / vh = the viewport size in the same space (innerWidth /
  innerHeight). The app scales by WebView px / vw (and / vh), so TV zoom and density need no care on the web side.
  Without vw / vh: CSS px x display density. `{"cmd":"rect"}`, w or h <= 0, or a box within 0.5 % of the whole
  screen = full screen. A value that is not a number = refused (`rect`). The box is clipped to the screen.
- The rect is kept across `open` (zap inside the mini box) and taken while idle (used by the next open); `stop`
  (and an app-side end) clears it: the next play starts full screen unless the web sends `rect` again.
- In a box, fill / zoom show as fit (a SurfaceView is not clipped to the box); stretch / 16:9 / 4:3 as chosen.
  Subtitles move into the box (text size follows the box).
- No native rounded corners (a SurfaceView ignores clipToOutline): the web card shape gives them (the picture
  is seen only through the page's transparent hole).

## 1.3 (2026-12-16)
Needs a Zapp server that sends `requested` and `approved` in the TV app offer (Zapp 1.1+). Older servers: the TV
never updates itself (use adb).

**Changes**
- Web-only update trigger: updates are started in Zapp only. The TV starts one only when Zapp says it is requested
  AND approved for this TV (approved missing = not approved). Requested but not approved: the TV reports
  *awaiting approval* and downloads nothing until Zapp approves.
- Removed from the TV: the *Update to Zapp TV x* button and status line in TV app settings, the *Install now*
  dialog, the GitHub update notice (setting and daily check), the install-permission dialog, the 15-minute
  background update job and its follow-ups, the confirm notification (`POST_NOTIFICATIONS`,
  `USE_FULL_SCREEN_INTENT` gone). After the update 1.3 cancels the 1.2 job and deletes its notification channel.
- The TV sees a request at app start / resume, at the 5-minute check while the app is open (every 5 s while a
  request waits for approval and the app is in front) and at the boot / after-update check-in. A check-in that
  finds an approved request runs it once (one-time job, no polling).
- Own package only: the APK, the install session and the installer result must all be `com.brxdy22.zapp`.

**Kept**
- Version report (X-Zapp-App header, boot / after-update check-in), download with resume, sha256 + size +
  package + version + signing-certificate checks (again right before install), progress reports to Zapp
  (downloading, verifying, installing, installed, failed), never installs while something plays, 6-hour pause after
  a failure (a new *Update* / *Retry* in Zapp lifts it), silent install where Android allows it.
- Android's own install confirm screen where Android requires it. Without the app in front it opens at the next app
  start (Fire OS: by itself while the TV is in standby). No other prompt.

**Notes and limits**
- With the app closed and the TV already on, a new request is seen only at the next app start or TV restart: use
  the ADB helper for that case. Install permission is not asked for on the TV; Zapp shows *permission* until it is
  allowed in the TV settings.

## 1.2 (2026-12-16)
Works with any Zapp server that has the TV app update feature (same device calls and states as 1.1.1).

**Features**
- Background update: the TV app updates from your Zapp server without being open. A paired TV checks every
  15 minutes (one call to the server, which also shows its version in Zapp). Only when Zapp asks for an update
  does it download (resumes a broken download), check size, sha256, package, version and signing certificate,
  report progress, honour the approval step and install.
- Silent install where Android allows it (Android 12+, the app updating itself). Where Android needs its confirm
  screen and the app is not open: Zapp shows *awaiting confirm* ("confirm on the TV"), the TV shows a silent
  notification that opens the confirm screen, and the screen also opens at the next app start. Fire OS opens it by
  itself only while the TV is in standby.

**Improvements**
- Approval wait without the app open: a short follow-up check about every 90 s for up to an hour, then every
  15 minutes (no task stays running). A cancel in Zapp drops the downloaded file.
- Never installs while the TV app plays: the player leaves a small "playing" flag; a flag older than 10 minutes
  counts as stale. When the app is open, the in-app path runs as before.
- A background install waiting for its confirm screen is not tried again for a day, unless Zapp sends a new
  *Update* / *Retry*. An older unanswered install session is cleared before a new one starts.
- No toast over other apps when a background install fails.

**Notes and limits**
- Respects Doze and standby: WorkManager only, network required, no alarms, no foreground service, no wake lock
  of its own, no screen wake, no sound. Reports are best effort.
- New permissions (no prompt): `POST_NOTIFICATIONS` (Android 13+: off until allowed in the TV's settings; then
  the confirm waits for the next app start) and `USE_FULL_SCREEN_INTENT` (used only while the screen is on and
  Android allows it).
- Everything from 1.1.2 stays: check-in on boot and after updates, approval gate, *Install now*, 6-hour pause
  with run reset, GitHub notice silent when Zapp offers an update.
- `build.sh` no longer writes an extra `dist/zapp-tv.apk` copy.
- Release assets: `zapp-tv-1.2.apk`, `zapp-tv-1.2.apk.sha256`, `zapp-tv-1.2.json`.

## 1.1.2 (not released on its own, part of 1.2)
Works with any Zapp server (the version check-in uses the same device call as before).

**Fixes**
- Zapp now sees the new TV app version right after an update, without opening the app. Before, only an update
  through Zapp's own install path told the server, so an `adb install -r` (or any other installer) showed the
  old version in Settings > Devices until the app was next opened.

**Improvements**
- After any update (Zapp, adb, a store) and after the TV starts up, the app checks in once in the background
  with your paired Zapp server (https hostname only, device token). If the network is not up yet it tries a few
  more times over about 2 minutes, then stops. An update through Zapp also sends its *installed* report then.
- Not paired: nothing happens. No screen, no wake-up, no notification, no sound, no timers or wake locks.

**Notes and limits**
- No new permission: `RECEIVE_BOOT_COMPLETED` (normal, no prompt) was already in the app through the launcher-row
  scheduler; it is now also declared directly for the start-up check-in.
- A TV app that was force-stopped gets no start-up check-in until it is opened once (Android rule).
- Release assets: `zapp-tv-1.1.2.apk`, `zapp-tv-1.1.2.apk.sha256`, `zapp-tv-1.1.2.json`.

## 1.1.1 (not released on its own, part of 1.2)
Works with any Zapp server that has the TV app update feature; the approval step and run number need a server
that sends them (older servers: same as 1.1).

**Features**
- Approve the update from Zapp or on the TV: when Zapp asks for an OK first, the TV downloads and checks the
  APK, reports *awaiting approval* and waits. It installs once you approve in Zapp, or when you press
  *Install now* on the TV (small dialog when nothing plays, or the button in the TV app settings; works even
  when the server does not answer). Android's own confirm screen still shows.
- Cancel in Zapp drops it: the TV deletes the downloaded file and stops waiting (no failure reported). A new
  version offered meanwhile is picked up the normal way.

**Improvements**
- Finer progress in Zapp: download percent every 5 % or every 2 s (100 % once, after the sha256 check), plus
  *waiting* (something plays) and *installing* (right before the install starts).
- Retry from Zapp works at once: a new Update / Retry run lifts the 6-hour pause after a failed try. The TV
  app's own update button still ignores the pause.
- A status report that did not get through is sent once more after a short pause.
- A complete, checked download is used again after a quick app restart (size and sha256 must still match).

**Security**
- Right before install the file is checked again: size, sha256, package name, version code and signing
  certificate. Any mismatch stops the update.

**Notes and limits**
- The TV asks the server about the approval every 5 s only while an update waits and the app is open.
- Release assets: `zapp-tv-1.1.1.apk`, `zapp-tv-1.1.1.apk.sha256`, `zapp-tv-1.1.1.json`.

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
