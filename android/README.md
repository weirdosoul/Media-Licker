# Media Licker for Android

The Media Licker web interface as a small Android app. Everything runs on the phone: the app
starts its own server on `127.0.0.1`, runs `yt-dlp` there and saves into
`Download/Licker`. No login, no tracking, no Railway or Cloudflare.

Built by [Sidharth S (@zidhuxd)](https://github.com/zidhuxdev).

## What it does

- Paste a link, or use **Share** in another app and pick Licker. Sharing opens a small
  sheet over that app listing MP3 and every resolution with its size: pick one, tap
  **Download** and carry on.
- The title and thumbnail appear first, while yt-dlp is still reading the qualities.
- Open the app with a link copied and it asks whether to download from it. Each copy is asked about once.
- Every quality the source has up to 4K, MP3 audio and the thumbnail.
- YouTube playlists: pick the videos and one quality (1080p to 360p, or MP3). Up to 200 videos,
  saved in a folder named after the playlist.
- Downloads continue in the background with a progress notification. Ones started from the
  share sheet also notify you when the file is saved.
- A queue of several ends with a single **All downloads complete** notification, and
  **Cancel all** on **Files** stops the whole queue.
- A dropped connection does not fail a download: it waits and carries on from where it stopped.
- If YouTube asks for a bot check, the queue pauses and tries again, for up to about an hour.
- **Files** shows what is downloading and what is saved, with open, share and remove.
- Switching tabs keeps the video or playlist you opened, until you tap **New link**.
- **Settings** sets how many downloads run at once (1 to 5, normally 2).
- A shared playlist can be downloaded whole from the sheet. Videos already saved at that
  quality are skipped, and the app warns when the rest will not fit.
- **Clip a part** (optional) saves only the time you type, such as 0:30 to 1:00.
- **Files** plays videos and music inside the app, and can search, sort and delete them.
- **Settings** picks the download folder (the default is `Download/Licker`) and lists the supported
  sites.

Needs Android 10 or newer on a 64-bit ARM phone.

## First launch

The app asks to download its engine (about 26 MB), and checks each file's SHA-256:

| Part | From |
| --- | --- |
| Python 3.14 | python.org (official Android build) |
| yt-dlp | github.com/yt-dlp/yt-dlp releases |

FFmpeg, FFprobe and QuickJS are inside the APK, because Android does not allow an app to run
programs it downloaded after installation. **Settings → Check for updates** looks for a newer app
release, and installs a newer yt-dlp on the spot if there is one. Python, FFmpeg and QuickJS update with the app.

## Build it

You need the Android SDK (platform 36), an NDK (r28 or newer), JDK 17 or newer, `make` and
`pkg-config`.

```bash
cd android
./native/build-native.sh        # FFmpeg, LAME, QuickJS and the Python launcher
./gradlew assembleRelease       # app/build/outputs/apk/release/app-release.apk
```

For an x86_64 emulator: `./native/build-native.sh x86_64`, then
`./gradlew assembleDebug -Pabi=x86_64` (the engine download is ARM only, so setup will not
finish there).

### Signing a release

Without `android/keystore.properties` the release APK is signed with the debug key, which is
fine for testing but not for publishing. Create your own key and keep it safe: updates must be
signed with the same one.

```properties
storeFile=release.jks
storePassword=...
keyAlias=medialicker
keyPassword=...
```

## Layout

| Path | What |
| --- | --- |
| `app/src/main/assets/web` | The interface (HTML, CSS, JavaScript, fonts) |
| `.../LocalServer.kt` | On-device server and its API |
| `.../ShareActivity.kt` | The sheet shown when a link is shared |
| `.../Qualities.kt` | Resolutions and sizes for that sheet |
| `.../Clip.kt` | The times of a clip |
| `.../PlayerActivity.kt` | The built-in video and music player |
| `.../Engine.kt` | First-launch download and verification |
| `.../YtDlp.kt`, `Jobs.kt` | Format selection, queue, saving to Downloads |
| `.../Preview.kt`, `Updates.kt` | Instant link preview, update check |
| `native/` | Build script and the Python launcher |

## Differences from the web app

- MP4 downloads prefer H.264, but a source that only offers VP9 is saved as it is instead of
  being re-encoded on the phone.
- Browser impersonation (`curl_cffi`) is not available on Android.
- Some sites, YouTube in particular, may rate-limit a connection or ask for a bot check. The app
  cannot sign in, so those links fail until the site lets the connection through again.

## Licences

Media Licker is MIT licensed. The APK includes [FFmpeg](https://ffmpeg.org) and
[LAME](https://lame.sourceforge.io) (LGPL 2.1 or later, built as described in
`native/build-native.sh`) and [QuickJS](https://bellard.org/quickjs/) (MIT). Python (PSF
licence) and yt-dlp (Unlicense) are downloaded by the app. Fonts are under the SIL Open Font
Licence.
