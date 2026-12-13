<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="bot/web/public/logo-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="bot/web/public/logo-light.svg">
    <img alt="Media Licker" src="bot/web/public/logo-light.svg" width="420">
  </picture>
</p>

[![License: MIT](https://img.shields.io/badge/License-MIT-22c55e.svg)](./LICENSE)
[![yt-dlp](https://img.shields.io/badge/Powered%20by-yt--dlp%20%2B%20FFmpeg-FF0000)](https://github.com/yt-dlp/yt-dlp)

**Media Licker** is a fast, open-source, dual-interface (**Web App + Telegram Bot**) video and audio downloader powered by **`yt-dlp`**, **`FFmpeg`**, **Cloudflare Pages & Workers**, and **Railway**.

- **Live Web App:** [licker.zidhuxd.com](https://licker.zidhuxd.com)
- **Android App:** [Download the APK](https://github.com/zidhuxdev/Media-Licker/releases/latest) ([details](#android-app))
- **Author:** [zidhuxd](https://github.com/zidhuxdev)

---

## Key Features

- **Quality-First Probe (Up to 4K / 2160p):** Paste any supported URL to inspect available resolutions (`2160p`, `1440p`, `1080p`, `720p`, `480p`, `360p`), MP3 audio (`320kbps`), and thumbnail with accurate file sizes before downloading.
- **Single-Pass `yt-dlp` Extraction:**
  - Enforces strict **H.264 + AAC + `+faststart` MP4** compatibility inside `yt-dlp` extraction for `1080p` and below (and native H.264 sources) so files play smoothly on macOS QuickTime, iOS, Safari, and Windows.
  - Serves native **VP9 + Opus WEBM** for `2K 1440p` and `4K 2160p` streams with zero slow server-side CPU re-encoding.
- **Resumable Parallel Downloads:** The finished file comes down over 4 parallel HTTP `206` byte-range connections (measured fastest for this setup: 12.5 MB/s vs 8.4 MB/s single). Each piece is checked, retried with backoff, resumed from its last byte, and cut and retried if it stalls, with live progress, speed, and automatic device save (`cache-control: no-store`, immediate post-transfer server temp cleanup).
- **Clean Studio UI:** One link box, paste-to-open `/lick/{id}` pages that hide the link and expire after 10 minutes, a dark glass design that works on phones, and inline per-row progress controls.
- **Dual Web + Telegram Bot:** Shared `JobManager` engine supporting Telegram Bot API webhooks (49 MB auto-fit) or optional Local Bot API / GramJS MTProto for up to 2 GB uploads.
- **Built-in Security & Reliability:** Multi-layer SSRF guard (IPv4, IPv6, NAT64, CGNAT, fail-closed DNS), Durable Object sliding-window rate limiting (`EdgeGuard`), timing-safe internal secrets, and bundled `bgutil` PO token provider support.

---

## Run it on your computer

All you need is **[Node.js 20+](https://nodejs.org)** and **Git**. Clone the repo, enter `bot`, and run one command:

```bash
git clone https://github.com/zidhuxdev/Media-Licker.git
cd Media-Licker/bot
npm run local
```

`npm run local` takes care of everything automatically:
- Installs all Node.js packages for the server and web app (if not already installed).
- Downloads and installs **`yt-dlp`** (and installs **`ffmpeg`** if missing and supported on your system) if not already installed.
- Builds the web UI and starts your local web server in the same terminal window at **http://localhost:8080**, then opens it automatically in your browser.

<details>
<summary><b>Useful options</b>: keep in terminal without auto-opening, custom port, or hot-reload dev mode</summary>

- **Print the URL without opening a browser window:** `npm run local -- --no-open`
- **Use a custom port:** `npm run local -- --port 3000`
- **Frontend + backend live-reload dev mode** (runs both in one window and opens `http://localhost:5173`): `npm run local -- --dev`
- **Install dependencies & tools only** (without starting the server): `npm run setup`

</details>

> The Telegram bot is optional. To turn it on, copy `env.example` to `.env`, put your bot token from [@BotFather](https://t.me/BotFather) in `BOT_TOKEN`, and run `npm run local`.

---

## Android app

**Licker** is Media Licker as a small (about 5 MB) Android app. The whole downloader runs on your phone: no login, no tracking and no server of ours.

**[Download the latest APK](https://github.com/zidhuxdev/Media-Licker/releases/latest)**. It needs Android 10 or newer on a 64-bit ARM phone.

- **YouTube playlists:** pick the videos and one quality (1080p to 360p, or MP3). Up to 200 videos, saved in a folder named after the playlist. Videos you already saved are skipped, and you are warned if the phone is short of space.
- **Share to save:** share a link from another app and a small sheet opens over it with every quality and its size, or a whole playlist in one tap. Or copy a link and open Media Licker.
- **Clip a part:** optionally enter a start and end time to keep only that section.
- **Built-in player:** play saved videos and music without leaving the app.
- **Progress in the notification**, and one "All downloads complete" when a queue of several ends.
- **Files page:** what is downloading and what is saved, with search, sorting, **Delete** and **Cancel all** for a long queue.
- **Parallel downloads:** choose 1 to 5 at a time in Settings.
- **Flaky connections:** a download that drops waits, then carries on from where it stopped.
- **Your folder:** files go to `Download/Licker`, or any folder you pick in Settings.
- **Instant previews:** the title and cover show first, while the rest loads.
- **Supported sites:** YouTube, Instagram, Facebook, TikTok, X, Reddit, Vimeo, SoundCloud, Twitch, Pinterest, LinkedIn, Tumblr, Bluesky, Telegram and many more through yt-dlp. Private and sign-in-only posts cannot be saved.

1. Open the downloaded `.apk` on your phone. Android will ask you to allow installs from your browser or file manager. A browser may warn that the file might be harmful, as it can for any app from outside Google Play. You can check the file against the SHA-256 in the release notes.
2. If Play Protect offers to scan the app, let it. The app is not on Google Play, so Android may not know it yet.
3. On first launch, tap **Download and set up** (about 26 MB: Python and yt-dlp, both checked by SHA-256).
4. Paste a link, or use **Share** in another app and pick Licker. Files are saved to `Download/Licker`, or to the folder you choose in Settings.

Some sites, YouTube in particular, may refuse a connection or ask for a bot check. The app cannot sign in, so those links fail until the site lets the connection through.

Official releases are signed with this certificate (SHA-256):

```
9d90be67b324b4eec0855336d7c04f98a2e2b301d43600bd894daa304812a873
```

The source is in [`android/`](./android). To build it yourself, see the [Android guide](./android/README.md).

---

## Put it online

Follow the short [deployment guide](./bot/README.md#put-it-online): the downloader runs on **Railway**, and the website and API run on **Cloudflare** (free plan works).

---

## License

Licensed under the [MIT License](./LICENSE) by **zidhuxd**.
