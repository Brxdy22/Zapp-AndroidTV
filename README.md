# Zapp-AndroidTV

The Android TV and Fire TV app for **Zapp**, the self-hosted IPTV player for Dispatcharr.
Server repo: [Zapp server](https://github.com/Brxdy22/zapp).

Version 1.2 (latest release: 1.2). Author: Brxdy22. MIT licence ([LICENSE](LICENSE)). Third-party licences: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
Version history: [CHANGELOG.md](CHANGELOG.md).

## What it is

- **A WebView shell around the Zapp web app.** The web app stays the source of truth: guide, movies, series,
  search, settings and the TV remote layout (D-pad focus, 10-foot layout) all come from your Zapp server. A new
  server version brings new screens without a new APK.
- **A native Media3 (ExoPlayer) player as the main player.** Live TV and VOD play in a native player under a
  see-through WebView, so the Zapp controls stay on top. It handles HLS, audio and subtitle tracks, Dolby / DTS
  passthrough, night mode, A/V delay, frame-rate match, HDR / Dolby Vision output and picture shape.
- **The web player as fallback.** Choose *Web* per device in the TV app settings, or let the app fall back on its
  own: a channel that fails in the native player falls back to the web player for that session, and after 3 engine
  or device faults in 24 hours Native turns itself off on that TV.
- **Sign-in by pairing.** No keyboard, no Dispatcharr password on the TV. The TV shows a code and a QR code; you
  approve it in the Zapp web app. Each TV gets its own token that you can revoke.
- **Launcher rows.** Continue watching (Watch Next), Zapp favourites and the server's home rows on the TV home
  screen.

## Supported devices

| | |
|---|---|
| Android | Android TV / Google TV, Android 7.0 (API 24) or newer |
| Fire TV | Fire OS 6 or newer (Fire TV Stick and similar) |
| Target SDK | 34 |
| Package | `com.brxdy22.zapp` |
| Server | Zapp 1.0 (older servers work, newer TV features need the matching server) |

Tested on a Google TV box, an older Android TV (Android 10) and a Fire TV stick (Android 7.1 based).
Phones and tablets can run it, but it is built for a remote.

## Server address: use the Zapp hostname over https

Point the TV at your Zapp **hostname over https**, for example `https://zapp.example.com`, served by your reverse
proxy (Traefik, Caddy, nginx). Do **not** use a LAN IP and port such as `http://<ip>:<port>`:

- the native player and the launcher rows need an https hostname. On plain http, an IP address or `localhost`
  the app still opens Zapp, but plays with the web player and shows no home rows;
- Zapp is meant to run with no published ports; only the reverse proxy reaches it.

Set `ZAPP_PUBLIC_URL` on the server to the same address so the pairing QR code points there.

## Install (sideload)

Get `zapp-tv-1.2.apk` from the [1.2 release](https://github.com/Brxdy22/Zapp-AndroidTV/releases/tag/v1.2) of this repo
(or the newest one on the [Releases page](https://github.com/Brxdy22/Zapp-AndroidTV/releases)), or build it yourself
(see below). It needs Zapp server 1.0 or later ([Zapp server](https://github.com/Brxdy22/zapp)); updates from Zapp
(in-app and in the background) need Zapp server 1.1 or later.

### With adb (any Android TV or Fire TV)

1. On the TV, turn on developer options and **ADB debugging** (Fire TV: Settings > My Fire TV > Developer options;
   Android TV: Settings > Device preferences > About, press *Build* 7 times, then Developer options).
2. From a computer on the same network:

       adb connect <tv-address>:5555
       adb install -r zapp-tv-1.2.apk
       adb shell am start -n com.brxdy22.zapp/.MainActivity --es url https://zapp.example.com

   Accept the debugging prompt on the TV the first time. The `url` extra is optional: the TV asks
   "Use this Zapp server?" before it uses it, so another app cannot switch the server for you.
3. Turn ADB debugging off again if you do not need it.

### Without a computer

Install a file manager or downloader app on the TV, allow it to install unknown apps, open the APK link or file
and install it.

## First start and pairing

1. Open **Zapp** from the TV home screen. On the first start the app asks for the **Zapp server address**
   (unless you passed `url` above). Type the https hostname and press *Save*.
2. The TV shows a **pairing code** and a **QR code**.
3. Scan the QR code with a phone, or open the Zapp web app on any device and go to **Settings > Devices**, enter
   the code, name the TV and pick the **profile** it watches as (for example the main profile or a kids profile),
   then press **Pair device**. The browser must be signed in.
4. The TV signs in by itself and opens Zapp.

Revoke a TV in **Settings > Devices**; it goes back to the pairing screen. Changing the server address in the TV
app signs the TV out and asks for a new pairing.

## Updating

- Install the new APK over the old one: `adb install -r zapp-tv-<version>.apk` (or with a file manager).
  Pairing and settings stay.
- The APK must be signed with the same key as the installed one. If not, Android refuses the update: uninstall,
  install the new APK and pair again.
- Go back to an older version with `adb install -r -d zapp-tv-<older>.apk`.
- **From your Zapp server (1.1+):** ask for the update in Zapp Settings, or open the TV app settings and press
  *Update to Zapp TV x* when it shows. The app downloads the APK from your Zapp server (https hostname only),
  checks size, sha256, package name, version and signing certificate, and waits until nothing plays. Android
  shows its install confirm screen. The first time, Android asks you to allow Zapp to install apps; the app
  opens that settings screen for you (Fire TV: *Apps from Unknown Sources* in Developer options).
- **Approval (1.1.1+, with a Zapp server that sends it):** when Zapp asks for an OK before install, the TV
  downloads and checks the APK, then waits. It goes on when you approve it in Zapp (the TV asks every 5 s
  while it waits and the app is open) or press *Install now* on the TV (a small dialog when nothing plays, or
  the button in the TV app settings). Cancel it in Zapp and the TV deletes the file. Right before install the
  file is checked again (size, sha256, package, version, signing certificate). A new *Update* / *Retry* in Zapp
  lifts the 6-hour pause after a failed try. Older servers: no approval step, same as 1.1.
- Optional update notice: in the TV app settings, tick *Tell me when a newer TV app is on GitHub*. The app then
  checks this repo's latest release at most once a day and shows a short notice. It never downloads or installs
  anything. Off by default.
- The Zapp web app shows each TV's app version in **Settings > Devices** and on the Server tab, with a hint when
  a TV app is older than the server expects. Since 1.1.2 the TV checks in on its own in the background right
  after any update (Zapp, adb, a store) and after the TV starts, so the new version shows without opening the
  app (paired TVs only; a few tries over about 2 minutes while the network comes up, no screen, no wake-up).
- **Background update (1.2+):** the TV app does not need to be open. Every 15 minutes (Android's minimum, only
  with network, Doze respected) a paired TV makes one call to its Zapp server. Only when Zapp asks for an update
  does it download, check and install, with the same rules as above (approval, 6-hour pause, *Retry* lifts it).
  While it waits for approval it looks again about every 90 s for up to an hour, then every 15 minutes. It never
  installs while the TV app plays; when the app is open, the in-app path above runs instead.
  - Android 12+ (for example Google TV): the install asks for no confirm where Android allows it (an app
    updating itself); else as below.
  - Android 10/11 (for example a Sony TV): Android's confirm screen is needed. Without the app open the TV shows
    a silent notification (*Zapp TV x is ready*) that opens it, and the screen also opens the next time you
    start the app. Zapp shows *awaiting confirm* ("confirm on the TV").
  - Fire OS (Android 7/9): the confirm screen opens by itself only while the TV is in standby (never over
    another app in use); else the notification and the next app start, as above.

## Launcher rows (home screen)

- **Watch Next / Continue watching**: films and episodes you are part way through.
- **Zapp favourites**: your favourite channels; a card opens the channel.
- **Home rows**: one launcher row per row the server offers for your profile (for example live now). Live cards
  show what is on now and next, with times in the TV's 12 h / 24 h format.

Rows follow the TV's profile: when a TV moves to another profile, the old rows are removed first. They refresh
about every 15 minutes, and sooner when a programme changes. Rows need the https hostname (see above). Some launchers
add new app channels only after you enable them in the home screen settings (*Customize channels*); some
launchers do not show app channels at all.

## Remote keys

| Key | What it does |
|---|---|
| D-pad, OK | Move and select. Hold OK on a title or channel for its menu (play, details, watched, favourite). |
| Back | One step back (close a menu, leave full screen, previous page). |
| Hold Back (about half a second) | Menu: Exit Zapp, TV app settings, Cancel. |
| Up / Down, CH+ / CH- | Change channel while watching live. Number keys jump to a channel. |
| Play/Pause, Play, Pause | Play and pause. |
| Fast forward, Rewind | Skip forward and back. |
| Next, Previous | Next and previous item or channel. |
| OK on the "no connection" screen | Retry. |

The screen stays on only while something plays; when idle the TV may sleep as usual.

## TV app settings (per device)

Open them with **hold Back > TV app settings**. They are stored on that TV only.

| Setting | Choices | Notes |
|---|---|---|
| Zapp server address | https hostname | Changing it signs the TV out. |
| Update notice | on / off | Off by default, see Updating. |
| Player | **Native (recommended)** / Web | Native needs an https hostname. If Native turned itself off after 3 faults in 24 h, the note says so; choose Native again to reset. |
| Audio passthrough (native player) | **Auto** / Off (decode) | Auto sends Dolby / DTS to the TV or soundbar; night mode and A/V delay switch to decoded sound when the TV can decode the codec. |
| Frame-rate match (native player) | Off / **VOD only** / VOD + live | Switches the TV to the film's frame rate at the same resolution; the screen may go black for a moment. Needs the TV's own *Match content frame rate* setting not set to *Never* (Android 12+). |

Web app settings (theme, language, guide, profile) live in the Zapp web app as usual.

## Build from source

You need Docker (the build runs in `ghcr.io/cirruslabs/android-sdk:36` with Gradle 8.13; the first run downloads
Gradle into `.cache/`, which git ignores).

    ./build.sh                                      # release APK, signed with your key
    ./build.sh -PzappUrl=https://zapp.example.com   # same, with a default server address baked in

Output: `dist/zapp-tv-<version>.apk` and a copy `dist/zapp-tv.apk`. Without `zappUrl` the app asks for the server
on first start.

A debug build (debug key, WebView debugging on) and the unit tests need no release key:

    docker run --rm -u "$(id -u):$(id -g)" -e HOME=/work/.cache -e GRADLE_USER_HOME=/work/.cache/gradle \
      -v "$PWD":/work -w /work ghcr.io/cirruslabs/android-sdk:36 \
      .cache/gradle-8.13/bin/gradle --no-daemon assembleDebug testDebugUnitTest

(Run `./build.sh` once first, or unpack Gradle 8.13 into `.cache/gradle-8.13` yourself.)

Stack: Kotlin, Android Gradle Plugin 8.13, compileSdk 36, Java 17, Media3 1.11. R8 / minify is off.

## Release signing

Release APKs are signed with APK Signature Scheme v2 + v3 (no v1). The key never goes in the repo.

1. Create a keystore (PKCS12) with `keytool` and keep it outside the repo, in a folder only you can read.
2. Next to it, create `keystore.properties`:

       storeFile=release.p12
       storePassword=<store password>
       keyAlias=<key alias>
       keyPassword=<key password>

   `storeFile` is relative to the properties file.
3. Point the build at it: `ZAPP_KEYSTORE_PROPS=/path/to/keystore.properties ./build.sh` (Gradle also takes
   `-PzappKeystoreProps=...`). `build.sh` mounts that folder read-only into the build container.
4. A release build without the key stops with a clear error.
5. Check an APK: `apksigner verify --verbose --print-certs dist/zapp-tv.apk`.

Keep an off-machine backup of the keystore and its passwords. An APK signed with another key cannot update an
installed one (uninstall, reinstall, pair again). Never commit the keystore, `keystore.properties` or passwords.

### Release assets

Each GitHub release (tag `v<version>`, not a pre-release) carries three assets. The Zapp server can fetch the APK
from them on its own (Zapp Settings > TV app), so keep the names exact:

- `zapp-tv-<version>.apk`: the signed release APK.
- `zapp-tv-<version>.apk.sha256`: one `sha256sum` line (`<hex>  zapp-tv-<version>.apk`).
- `zapp-tv-<version>.json`: `{"versionName": "<version>", "versionCode": <code>}`.

The release notes end with a `versionCode: <code>` line as a fallback. Make the two small files with:

    cd dist && sha256sum zapp-tv-1.2.apk > zapp-tv-1.2.apk.sha256
    printf '{"versionName": "%s", "versionCode": %s}\n' 1.2 34 > zapp-tv-1.2.json

## Troubleshooting

- **Plays with the web player, or no home rows.** The server address is http, an IP address or `localhost`. Use
  the https hostname. Also check *Player* in the TV app settings.
- **"Native was turned off after 3 failures in 24 h".** The native player hit engine or device faults on this TV.
  Stream and network errors do not count. Choose *Native* again in the TV app settings to reset it.
- **Back on the pairing screen.** The TV was revoked in Settings > Devices, or the server address changed. Pair
  again.
- **"No connection" / server error screen.** Check the server and the reverse proxy, then press OK to retry. After
  TV sleep the app reloads by itself.
- **Update refused (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).** The new APK has another signing key. Uninstall, install,
  pair again.
- **Black picture with sound on Fire TV.** Use the native player (default) and keep the server up to date.
- **Screen goes black for a moment when a film starts.** Frame-rate match switching the TV mode. Set it to *Off* if
  you do not want it.
- **No surround sound / no sound on a soundbar.** Try *Audio passthrough: Off (decode)*.
- **Rows missing on the home screen.** Enable the Zapp channels in the launcher's home screen settings, and use
  the https hostname. Some launchers do not show app rows.
- **Logs.** With adb: `adb logcat -s ZappZap ZappAudio ZappTest`. Logs carry times and error classes only, no
  addresses or tokens. Debug builds only: a test helper for automated checks listens to a broadcast that only
  `adb shell` may send (release builds do not contain it).

## Privacy and security

- The TV stores only the server address, its device token and its own settings. The token is encrypted with
  Android Keystore in the app settings, and the WebView also keeps it as a login cookie (HttpOnly, server origin
  only) in its own cookie store, which is not Keystore-encrypted. Both stay in the app's private storage; unpair or
  a server change clears them.
- The WebView stays on your Zapp server's origin. Other web links open outside the app; anything else is blocked.
- WebView debugging is on in debug builds only. Backups are off (`allowBackup=false`).
- In-app update (1.1+): `REQUEST_INSTALL_PACKAGES` is used only to install a newer Zapp TV APK from your own Zapp
  server, after the size, sha256, package name, version and signing-certificate checks. It never installs other
  apps and never acts while something plays.
- Start-up check-in (1.1.2+): `RECEIVE_BOOT_COMPLETED` (already present before through the launcher-row scheduler) lets a paired TV send one GET to its own Zapp server
  after the TV starts (same call the open app makes every 5 minutes). No screen, no wake lock, no timers.
- Background update (1.2+): a WorkManager job every 15 minutes (no alarms, no foreground service, no wake lock
  of its own). `POST_NOTIFICATIONS` / `USE_FULL_SCREEN_INTENT` are only for the confirm notification; the app
  never asks for them at runtime and never asks for overlay rights. The notification is silent; full screen
  only while the screen is on (it never wakes a TV). Android 13+ with notifications off: the confirm screen
  waits for the next app start.
