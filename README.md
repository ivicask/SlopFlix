<h1><img src="docs/icon.png" alt="" height="32" align="center" /> SlopFlix</h1>

**A fast Plex, Jellyfin and Emby player for Android phones and Android TV boxes**, built on the
[Nova Video Player](https://github.com/nova-video-player/aos-AVP) engine, with a remote control and settings panel you
open in any browser.

<p>
  <a href="#download"><b>Download</b></a> ·
  <a href="#why-slopflix-exists">Why</a> ·
  <a href="#built-for-speed">Speed</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#what-slopflix-adds">What's new</a> ·
  <a href="#slopflix-vs-plezy">SlopFlix vs Plezy</a> ·
  <a href="#support">Support</a>
</p>

<p align="center">
  <img src="docs/screenshots/home.jpg" alt="Home" width="200" />
  <img src="docs/screenshots/library.jpg" alt="Library" width="200" />
  <img src="docs/screenshots/settings.jpg" alt="Settings" width="200" />
</p>
<p align="center">
  <img src="docs/screenshots/player.jpg" alt="Player" width="620" />
</p>

> SlopFlix is an independent fork of [Plezy](https://github.com/edde746/plezy) by edde746. It is **not** made,
> endorsed or supported by the Plezy project or by Nova Video Player, so please don't report SlopFlix problems to them.

## Why SlopFlix exists

On a **Homatics Box 4K V2**, after about 20 minutes of playback the picture began to stutter while the sound played on,
in both the official Plex app and Plezy. SlopFlix started as a diagnostics build of Plezy to find out why, with logs
and a web page to collect them (now the [web remote](#the-web-remote)), and grew into its own app when the
[Nova Video Player](https://github.com/nova-video-player/aos-AVP) engine replaced mpv.

### Plex or Jellyfin stuttering on your Android TV box?

If you searched for something like *"Plex stutters after 20 minutes"*, *"video stutters but audio keeps playing"*,
*"Homatics Box 4K Plex stutter"* or *"Jellyfin choppy playback on Android TV"*: that is the problem SlopFlix was made
for. It plays through Nova's engine instead of ExoPlayer or mpv, with hardware decoding first, the TV's refresh rate
matched to the film, adjustable read-ahead for the network, and the engine's own dropped-frame counters in the
[web remote](#the-web-remote) so you can see what your box is doing. It is free and open source: install the APK
next to your current app and compare on the same film.

## Built for speed

SlopFlix is Plezy cut down to what an Android phone or TV box needs, with a faster player inside.

- **Current Nova engine, current FFmpeg.** Playback runs on the avos engine from Nova Video Player's latest source,
  built into the app with **FFmpeg 9.1** and **dav1d 1.5.5** (AV1). Hardware decoding goes first and FFmpeg takes over
  anything the chip can't do, so nearly every file plays without transcoding on the server: HEVC, AV1, VP9 and H.264
  video, Dolby and DTS audio, MKV, MP4 and TS files.
- **Nova replaces mpv** rather than sitting beside it: one video engine in the app and in memory.
- **A trimmed FFmpeg.** SlopFlix builds FFmpeg itself, with Nova's own recipe and patches, keeping every decoder and
  file format but dropping what the player never calls: the Opus library (FFmpeg's built-in Opus decoder does the
  job), the headphone-surround library and all but the handful of audio filters Nova uses. The filter library went
  from 3.8 MB to 0.2 MB, and the APK lost about 6 MB. How it's built: [`android/player/ffmpeg`](android/player/ffmpeg).
- **Cleaned up: about 280,000 lines of code removed.** The source is Android only (no iOS, tvOS, macOS, Windows or
  Linux apps, no mpv), and the app no longer starts the Sentry crash reporter or the Play Store billing client, two
  libraries that ran in the background of every launch.
- **Lighter on memory.** When a video starts, the artwork decoded for the screens behind it is released, leaving
  that memory to the player. That matters on boxes with 2 GB of RAM.
- **Precompiled startup.** A Baseline Profile recorded from real use tells Android which code to compile ahead of
  time, so the first launch and the first scroll through a library don't stutter.
- **Faster play start.** The stream opens while the TV switches its refresh rate instead of after, local Plex links
  can use plain http (less work for weak boxes), and the read-ahead buffer is adjustable.
- **One APK per device type**, about 37 MB for 64-bit and 31 MB for 32-bit devices, with the whole player and FFmpeg
  included and unused resources stripped.

## Download

Get the newest APK from the [**latest release**](https://github.com/ivicask/SlopFlix/releases/latest):

| Device | File |
| --- | --- |
| Phones and tablets (most made since 2017) | [`SlopFlix-arm64-v8a.apk`](https://github.com/ivicask/SlopFlix/releases/latest/download/SlopFlix-arm64-v8a.apk) |
| Android TV boxes and sticks, older phones | [`SlopFlix-armeabi-v7a.apk`](https://github.com/ivicask/SlopFlix/releases/latest/download/SlopFlix-armeabi-v7a.apk) |

Not sure which one? `armeabi-v7a` runs on every ARM device; `arm64-v8a` is a little faster where it fits.
Needs Android 7.1 or newer.

**Updates are built in.** SlopFlix checks the latest release here when it opens and offers the new version
(also under Settings → Advanced → Check for Updates). Android asks you to confirm each install; nothing installs
silently.

## What SlopFlix is

SlopFlix started from Plezy, a modern multi-platform client for Plex, Jellyfin and Emby, and keeps everything that makes
it good on Android:

- **Your libraries, all servers at once**: Plex, Jellyfin and Emby side by side, with cross-server search, Continue
  Watching, Next Up, collections, playlists, folders and an A–Z jump bar.
- **Explore and requests**: watchlists and trending rows from Trakt, MyAnimeList, Simkl, MDBList and Seerr, with
  requests straight from the app.
- **Music**: artists, albums, gapless queue, synced lyrics, background playback and a mini-player.
- **Live TV and DVR**: channels, guide, favourites and recordings.
- **Downloads**: movies, shows and music for offline viewing, with sync rules.
- **Watch Together**: share a six-letter code and watch in sync with friends, each from their own server, over the
  free public [Open Watch Party](https://openwatch.party) relays (Europe, North America, Asia) or your own.
- **Profiles**: Plex Home users and managed profiles, each with its own settings.

On top of that, SlopFlix replaces the player, adds a browser control panel and tunes the app for TV boxes.

## What SlopFlix adds

### A new player: Nova

Plezy plays video with mpv. SlopFlix plays everything through **Nova's avos engine**, the one inside Nova Video Player,
built into the app:

- **Hardware video decoding first** (MediaCodec), with FFmpeg software decoding as a fallback; audio is decoded by
  FFmpeg. Both are selectable per device.
- **HDR and Dolby Vision** on the TV's video plane, with a Dolby Vision mode switch.
- **Audio passthrough done properly**: Dolby Digital, DD+ (including Atmos inside E-AC3), TrueHD and DTS to your
  receiver or soundbar, with Nova's own IEC encapsulation, the system's, or a re-encode to AC3 for older receivers.
- **Audio controls**: maximum PCM channels, downmix to stereo, audio decoder and output choice, and a dynamic audio
  delay that follows the output's latency to keep lips in sync.
- **Match the TV's refresh rate** to the film, with play-start tuning: how long to wait for the TV, opening the stream
  while it switches, and keeping the rate between episodes so binge-watching doesn't blink the screen.
- **Network tuning**: how far ahead to read, and plain http for local Plex links (faster on weak boxes).
- **External subtitles** picked up next to the video, with live subtitle size and position (even below the picture).
  Size and position are remembered: set them once, from the player or the web remote, and every film, episode and
  subtitle file after that uses them.
- **Subtitle auto-sync (experimental)**: subtitles that are early, late or drifting? Turn on Auto-sync in the
  subtitle menu (or the web remote): SlopFlix listens to the film's audio, works out how far an external subtitle
  file (SRT, ASS, VTT) is off and shifts it to the speech, keeps checking as the film plays, and remembers it per
  film and subtitle. Light on CPU and memory; it needs people talking to work.
- **Subtitles that stay put**: one switch (on by default) keeps every subtitle type, plain text, styled ASS/SSA
  and Blu-ray/DVD picture subtitles (PGS/VobSub), at the size and place you set, measured on the screen. A wide
  film's black bars, a 4:3 episode or a file's own styling no longer make them jump, shrink or grow.

### The web remote

Turn on **Web Remote** (Settings → Advanced) and open the address it shows from any phone or computer at home:

- **Browse and play** your libraries, search, and pick what plays on the TV.
- **Control playback**: seek, chapters, next and previous episode, audio and subtitle tracks, subtitle search.
- **Every setting** of the app, laid out like the app, so you never have to type with a TV remote again.
- **Remote keys** for the whole app, the logs, and the engine's own diagnostics (dropped frames, frame rate, A/V sync,
  buffer).
- **Diagnostics download**: one zip with the app's logs, system log and device details, for a bug report.
- **Optional password**, start at boot, and protection against websites on your network talking to it.

<p align="center">
  <img src="docs/screenshots/web-player.jpg" alt="Web remote: player" width="300" />
  <img src="docs/screenshots/web-playback-settings.jpg" alt="Web remote: playback settings" width="300" />
  <img src="docs/screenshots/web-playback-settings-2.jpg" alt="Web remote: more settings" width="300" />
</p>

### Made for the couch

- **TV-friendly settings**: numbers change with − and + on the remote instead of a keyboard.
- **Picture quality on cards**: an optional faint "4K HDR" or "1080p DV" line on movies and episodes.
- **Home row card size**, library density, an OLED theme and a switch for the blurred Home backdrop (off: true black).
- **Title pages** show the time left, Start over and what's up next.
- **Lighter on small boxes**: see [Built for speed](#built-for-speed).
- **Built-in updater** from this page's releases.

### Accounts and privacy

- **Its own tracker registrations**: Trakt, Simkl and MDBList sign in with a short code on the service's site;
  MyAnimeList signs in inside the app (no third-party relay server).
- **No crash-report service, no analytics, no Play Store billing**: the app talks only to your servers and the
  services you connect. Logs stay on the device until you download them from the web remote yourself.

## SlopFlix vs Plezy

| | Plezy | SlopFlix |
| --- | --- | --- |
| Platforms | Android, iOS, macOS, Windows, Linux | **Android phones and TV boxes** |
| Video engine | mpv | **Nova (avos)**, hardware first |
| Passthrough | On/off | **Nova IEC, system or AC3 re-encode**, extra codecs, Atmos in E-AC3 |
| Refresh-rate matching | On/off | **On/off plus wait, open-during-switch and keep-rate tuning** |
| Dolby Vision | Profile conversion (mpv) | **Dolby Vision mode** on the video plane |
| Audio sync | Manual offset | Manual offset plus **dynamic delay** from the output |
| Subtitle size and place | Follow each film's shape and styling | **Same for every film** and subtitle type (text, ASS, PGS) |
| Browser control | No | **Web remote**: browse, play, all settings, logs, diagnostics |
| Number settings on a TV | Keyboard fields | **Remote steppers** |
| Quality line on cards | No | **Optional** (4K HDR, 1080p DV…) |
| Home card size | Fixed | **Adjustable** |
| Updates | App stores / GitHub | **Built-in updater** from GitHub releases |
| Crash reports | Sentry (sent automatically) | **Diagnostics zip** you download from the web remote; nothing is sent |
| Play Store billing | Yes | **None** |
| MyAnimeList sign-in | Through Plezy's relay server | **Inside the app** |
| Shaders, ambient lighting | Yes (mpv) | No (not available in Nova) |
| Discord Rich Presence | Desktop | No |

## Screenshots

<p align="center">
  <img src="docs/screenshots/home.jpg" alt="Home" width="220" />
  <img src="docs/screenshots/library.jpg" alt="Library grid with A–Z jump" width="220" />
  <img src="docs/screenshots/appearance.jpg" alt="Appearance settings" width="220" />
  <img src="docs/screenshots/advanced.jpg" alt="Advanced settings: web remote" width="220" />
</p>

## Trackers and Watch Together

The Trakt, Simkl, MDBList and MyAnimeList registrations are built into the release APKs: open Settings → Services
and connect. AniList needs a relay server and isn't offered.

Watch Together uses the public Open Watch Party relays by default. To run your own, host the
[Open Watch Party relay](https://openwatch.party) and enter its address under Settings → Advanced → Watch Together Relay.

## Support

SlopFlix is free and always will be. If it's useful to you, you can buy the developer a coffee:
[**PayPal**](https://paypal.me/SlopFlix) or [**Ko-fi**](https://ko-fi.com/slopflix).
Donations go to SlopFlix only, not to the Plezy or Nova projects; to support them, see their own pages.

Found a bug? [Open an issue](https://github.com/ivicask/SlopFlix/issues) with your device, Android version and,
if you can, the diagnostics zip from the web remote (Download all), or the log from Settings → Advanced → View Logs.

## Building

Requirements: JDK 17 and the Android SDK.

```
./gradlew :app-android:assembleRelease
```

The APKs land in `android/app/build/outputs/apk/release/`, one per ABI. Without a signing key
(`android/app/key.properties`), release builds are signed with the debug key and can't update an installed release.

Tracker registrations come from Gradle properties (for example `plezy.trackers.traktClientId` in
`~/.gradle/gradle.properties`) or environment variables; see `shared/build.gradle.kts`. A build without them leaves
those services out.

## Licence and credits

SlopFlix is free software under the [GNU General Public License v3.0](LICENSE), as Plezy is. This repository is the
complete corresponding source for the released APKs.

- [Plezy](https://github.com/edde746/plezy) by edde746: the app this is a fork of. "Plezy" and its logo are the Plezy
  project's; see [TRADEMARKS.md](TRADEMARKS.md) for its trademark policy, which this fork follows.
- [Nova Video Player](https://github.com/nova-video-player/aos-AVP) (Apache-2.0): the avos engine and its Java glue,
  under `android/player`.
- [FFmpeg](https://ffmpeg.org) 9.1 (LGPL-2.1), built for SlopFlix as described in
  [`android/player/ffmpeg`](android/player/ffmpeg), with [dav1d](https://code.videolan.org/videolan/dav1d) (BSD) and
  OpenSSL (Apache-2.0): linked by the Nova engine.
- [Open Watch Party](https://openwatch.party): Watch Together's protocol and public relays.

The licence texts of everything the app ships are in [`licenses/`](licenses/) and in the app under
Settings → About → Licenses.
