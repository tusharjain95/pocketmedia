# PocketMedia

A lightweight media server for Android. Share videos and music from internal storage or a USB/OTG drive to other devices on your network, and browse them from **Jellyfin clients** (best-effort compatibility, see below).

Built to run on old, spare Android phones and tablets (Android 5.0+): no transcoding, no native libraries, no database engine beyond SQLite, tiny APK.

> **Status: early scaffold.** The code has not yet been compiled or tested against real Jellyfin clients. Expect to iterate on client quirks. See [Known limitations](#known-limitations).

## Features

- Foreground service with an embedded HTTP server (NanoHTTPD), HTTP Range support for seeking
- Folders picked with Android's file picker (Storage Access Framework): USB/OTG drives, SD cards and most folders, no broad permission needed
- Optional "All files access" mode with an in-app folder browser, for folders the system picker refuses (Download, internal storage root)
- Built-in web player at `http://<device-ip>:8096`: sign in, browse, play in the browser (whatever the browser can decode)
- Incremental library scan with codec/duration detection via the platform `MediaExtractor`
- Jellyfin API subset: server info, login, libraries, item listing, playback info, direct streaming, thumbnails
- Jellyfin LAN auto-discovery (UDP 7359), so the server appears in the client's discovered list
- QR code with the server address, optional username/password, start on boot, battery-exemption shortcut
- Direct play only. Clients must be able to play the original files.

## Install

1. Download `PocketMedia.apk` from the [latest release](../../releases/latest). Every push to `main` publishes a new signed release automatically, and each one installs over the previous as an update.
2. On the Android device, allow installing from your browser/file manager, open the APK.
3. Open PocketMedia and add a folder: **Add folder** for USB/SD/picker folders, or **Add internal folder** for Download or all of internal storage (grants "All files access" first).
4. Tap **Start server**, then tap **Allow running in background** so the OS doesn't kill it.
5. In a Jellyfin client on the same network, pick the server from the discovered list, or enter the shown address (default port `8096`). Default login: user `user`, empty password. Change it under **Server settings**.

## Build

Requirements: JDK 17, Android SDK (platform 34), Gradle 8.9+.

```bash
gradle :app:testDebugUnitTest :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Optional: generate and commit a Gradle wrapper so contributors don't need Gradle installed:

```bash
gradle wrapper --gradle-version 8.9
git add gradlew gradlew.bat gradle/ && git commit -m "Add Gradle wrapper"
```

Or just open the folder in Android Studio.

## GitHub Actions

`.github/workflows/build.yml`:

- **Push to `main`**: runs unit tests, builds a signed release APK and publishes it as a GitHub Release (`v0.1.<run number>`, also marked "latest"). Assets: `PocketMedia-<version>.apk` and a stable-name `PocketMedia.apk`, so `https://github.com/<you>/pocketmedia/releases/latest/download/PocketMedia.apk` always points at the newest build.
- **Pull requests**: tests and build only, nothing is published.

The version code is the CI run number, so each release is newer than the last and Android installs it as an update.

### Signing

Updates only work when every APK is signed with the same key. The repo ships a **non-secret sideload key** (`signing/pocketmedia-sideload.jks`) so this works out of the box. Anyone can read it, so treat these APKs as convenience builds for your own devices.

To sign with a private key instead, add these repository secrets (Settings -> Secrets and variables -> Actions):

```bash
keytool -genkeypair -v -keystore release.jks -alias pocketmedia -keyalg RSA -keysize 2048 -validity 36500
base64 -w0 release.jks   # paste as KEYSTORE_BASE64
```

`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Switching keys later means uninstalling once and reinstalling, because Android rejects updates signed with a different key. Back up the private key.

### Publish to GitHub

```bash
git init -b main && git add . && git commit -m "Initial commit"
gh repo create pocketmedia --public --source=. --push
```

## Architecture

| File | Role |
|---|---|
| `ServerService` | Foreground service, wake/Wi-Fi/multicast locks, periodic and USB-event rescans |
| `MediaHttpServer` | Routing, auth tokens, Range streaming, thumbnails, info page |
| `Dto` | Jellyfin JSON shapes (user, library, item, media source) |
| `Scanner`, `Prober` | SAF tree walk and codec probing; keeps the old index if a drive is unplugged |
| `MediaDb` | SQLite index (plain `SQLiteOpenHelper`, no Room) |
| `Discovery` | UDP 7359 responder |
| `MainActivity` | Code-built single-screen UI |

Request path for playback: client -> `/Items/{id}/PlaybackInfo` -> `/Videos/{id}/stream?static=true` -> `ContentResolver.openFileDescriptor` -> seekable stream with `Content-Range`.

## Known limitations

- **Untested against real clients.** Findroid, the official Jellyfin Android app, Infuse and Swiftfin each have quirks; expect fixes in `Dto`/`MediaHttpServer`.
- Movies and music only: no TV series/season grouping, no metadata scraping, no posters beyond a video frame or embedded cover art.
- No transcoding, no HLS: unsupported codecs will not play (browsers in particular reject many MKV/HEVC/AC3 files). No subtitle serving yet.
- "All files access" is a restricted permission on Google Play; fine for sideloading and F-Droid.
- Plain HTTP, no TLS. Keep it on a trusted LAN; set a password if others share the network.
- USB filesystem support (exFAT/NTFS) depends on the device's Android version.
- Some manufacturers aggressively kill background apps; use the battery-exemption button and the vendor's "protected apps" setting.

## Roadmap

- DLNA/UPnP MediaServer (SSDP + ContentDirectory) for TVs and VLC
- External subtitle files (`.srt`) as Jellyfin subtitle streams
- Series/season detection from file names, poster images from folder art
- Wi-Fi hotspot helper for networks without a router
- F-Droid metadata

## License

MIT. "Jellyfin" is a trademark of its respective owners; this project is independent and not affiliated with it.

## Resume, watched status and settings export

- **Resume / Continue Watching:** clients report their position to the server, which stores it per file
  (resume position, watched, favorite). It survives rescans and shows in every client's "Continue watching".
  Under 5% watched isn't resumable; past 90% counts as watched.
- **Export / Import settings** (main screen): saves server name, login, port, folders, the server identity
  and (optionally) watch history to one JSON file. Import it on another device and clients that already
  signed in keep working. Internal-storage folders carry over; USB/SD folders must be re-added there
  (Android grants that access per device). The file contains your password, so keep it private.

## Troubleshooting log

Tap **Export diagnostic log** on the main screen and choose where to save the text file. It contains the device,
battery, Wi-Fi and memory state, every request the server handled, when each video stream started and ended (and
whether the client stopped early), scans, service lifecycle events, and a heartbeat line every minute. The previous
session is included too, so a crash or kill is visible. It never contains the password or login tokens, but it does
list file names and the phone's IP address.
