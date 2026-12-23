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

The repository holds **no signing key**. CI signs every release APK with two keys that exist only as
repository secrets (Settings -> Secrets and variables -> Actions):

| Secret | What it is |
| --- | --- |
| `UPLOAD_KEYSTORE_BASE64` | the upload keystore (`.jks`), base64-encoded |
| `UPLOAD_KEYSTORE_PASSWORD` | its store password |
| `UPLOAD_KEY_ALIAS` | its key alias (`upload`) |
| `UPLOAD_KEY_PASSWORD` | its key password |
| `LEGACY_KEYSTORE_BASE64` | the old sideload keystore, which still signs v1/v2 for Android 8.1 and older |

`signing/sign-release.sh` does the signing, and it is the only thing that can: `assembleRelease` now
produces an unsigned APK. The script checks the decoded keystore against `signing/keystore.sha256`,
refuses to output an APK that is not signed by the upload key in `signing/upload-key-sha256.txt`, and
refuses one that does not carry the rotation in `signing/lineage.bin`. A truncated secret or a wrong
file fails the build instead of publishing an APK nobody can install.

Why two keys: Android 9+ can follow a key rotation, so the APK carries the new key plus proof of
rotation from the old one, and installs over an install made with the old key. Android 8.1 and older
cannot follow a rotation and only accept an update signed by the key they already have, so the old key
still signs the v1/v2 signature for them. Nothing needs uninstalling on any Android version.

The old key's private key is public in this repository's history. It no longer signs anything Android
9+ trusts, and once a device has installed a build signed with the upload key, a malicious APK signed
with the old key is rejected by that device. It is kept only so Android 8.1 and older keep updating.

**Back up `UPLOAD_KEYSTORE_BASE64` outside GitHub** (password manager, offline copy). If the upload key
is lost, no future release can install over an existing install: every device would have to uninstall
and lose the app's data.

Do not delete `signing/lineage.bin`. Every release must carry it; without it a device already on the
upload key sees a different app and refuses the update.

Verify a release before trusting it:

```bash
apksigner verify --min-sdk-version 28 --print-certs PocketMedia.apk   # must show the upload key (signing/upload-key-sha256.txt)
apksigner lineage --in PocketMedia.apk --print-certs   # lists the old key, then the upload key
```

If an update is ever refused with "App not installed", do not uninstall yet: use **Back up everything**
first, then uninstall, install the new APK, and **Restore from backup**.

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
  (Android grants that access per device). The password is **not** in this file, so set it again after
  importing (a file exported by an older version still imports, its password is ignored).

## Backup and restore

**Back up everything** on the main screen writes one `.pmbackup` file with the SQLite index (which is also the
watch history) and the server settings. Media files are not copied; a rescan rebuilds the index from the folders.

**Restore from backup** checks before it changes anything:

1. the archive is unpacked into a staging directory and compared against the SHA-256 checksums it carries,
2. `PRAGMA integrity_check` runs on the staged index, plus a check that the tables and columns are the ones
   this version queries,
3. the settings in the archive are parsed but not applied yet,
4. the live index is copied to `media.db.rollback` and the current settings are snapshotted,
5. only then is the staged index swapped in, and the swapped-in file is checked again,
6. any failure puts the previous index and settings back.

So a backup that is truncated, damaged, or from a newer version leaves the app exactly as it was,
folder list included: a restore replaces the folders with the backup's, and any failure puts the previous
list back unchanged. A restore that
succeeds keeps the index it replaced as `media.db.rollback` next to `media.db`. Restore is refused while a library
scan is running. If the process is killed in the middle of a restore, the settings may already be the restored ones
while the index is not; running the restore again finishes the job.

No SQLite schema change was needed for any of this: the backup carries the same two tables and the same
`user_version`, and the app's own database version is unchanged.

## Password storage

The server password is encrypted with an AES-256-GCM key that lives in the Android Keystore and cannot be
extracted from the device (on Android 5.0/5.1, where the Keystore has no AES key API, it uses an RSA-2048
Keystore key instead). It is never written to an export or a backup, and never to the diagnostic log.

The login-token secret is sealed the same way, so a copy of the preferences file does not carry it; a settings
file still does, on purpose, because importing that file on another device is how clients that already signed in
keep working.

An install that already had a plain password in preferences encrypts it on the first start after the update, so
it keeps working with no action. If the Keystore key is gone - a phone restored from a backup, the app's data
restored onto another device, or a change to the screen lock - the password cannot be decrypted. The app then
keeps the server **off** and says so, with a prompt in **Server settings** to type a new password (or clear it).
It never silently falls back to open access, and it never locks you out: the app itself is the recovery path.
On a device where the Keystore is unusable (for example a very old phone with a broken keystore), the password is
kept in preferences as before rather than refusing to save it; that is logged, and it still never leaves the device.

## Pre-flight checks

Starting the server first checks the things that make a start impossible, and reports each one by name in the app
and in a notification instead of stopping silently:

| Check | What you see |
| --- | --- |
| Free storage under 50 MB | the free and required amount, and to free up space |
| Port already in use | the port number, and to close the other app or change the port in settings |
| Storage permission revoked | that "All files access" must be re-granted |
| SAF folder unavailable | which folder, marked unavailable in the list; the server starts anyway and serves the rest (USB unplugged, SD card removed) |
| Password can't be unlocked | to set a new password in settings |

## Troubleshooting log

Tap **Export diagnostic log** on the main screen and choose where to save the text file. It contains the device,
battery, Wi-Fi and memory state, every request the server handled, when each video stream started and ended (and
whether the client stopped early), scans, service lifecycle events, and a heartbeat line every minute. The previous
session is included too, so a crash or kill is visible. It never contains the password or login tokens, but it does
list file names and the phone's IP address.
