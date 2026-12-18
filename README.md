# Now Playing

A glassy Android companion for whatever you're listening to. Now Playing
detects the song playing in Spotify, YouTube Music, Apple Music, Tidal,
Amazon Music, SoundCloud, or any local player that publishes a media
session, and shows synced lyrics that light up word by word as they're sung.

## Features

- **Word-by-word lyric highlighting** — the current word glows as the artist
  sings it, using exact timings when available and estimating them across
  each line otherwise.
- **Auto-generated sync** — if a song only has plain (unsynced) lyrics,
  timing is generated automatically across the track.
- **Lyric translation (beta)** — lyrics in another language are translated
  into your choice of 103 languages, or your phone's language. Can be turned
  off in settings; translations may not always be accurate.
- **Song-start prompt** — when a new song starts and the app isn't open, a
  notification asks *"Do you want to use Now Playing?"* with Open / Not now
  actions. Can be turned off in settings.
- **Now Bar lyric pill (beta, 1.6)** — while a song plays, an Android Live
  Update shows the current lyric line and song progress in Samsung's Now Bar
  (lock screen), with Play/Pause, Next and Hide actions. It replaces the
  song-start prompt while enabled. On Samsung phones it may need
  Settings → Developer options → *Live notifications for all apps* turned on,
  because Samsung normally approves Now Bar apps individually. When One UI
  9.5 moves the Now Bar pill around the selfie camera, this same Live Update
  becomes the Dynamic Island-style pill.
- **Android Auto** — appears as a media app in the car, mirroring the playing
  song with synced lyrics in the playback queue. Tap a line to seek to it;
  play, pause, skip, and seek are forwarded to the source app.
- **Real bars (microphone, beta)** — the visualizer bars can listen through
  the microphone so they move with the actual song playing from the speaker,
  no screen-share popup. With headphones the microphone hears the room
  instead. Off by default; nothing is recorded or saved.
- **Clean icon set** — one rounded icon family across the app, the Now Bar
  pill, and the home-screen icon.
- **Ambient design** — album-art-driven background, audio visualizer, Inter
  typeface, and Ambient / Mini / Widget layouts.

## How it works

- A notification-listener service reads the active media session (title,
  artist, album, artwork, position) from the playing app.
- Lyrics are fetched from [LRCLIB](https://lrclib.net) using only the song
  title and artist.
- If translation is enabled, lyric text is sent to Google Translate
  (MyMemory as a fallback) and cached on the device.
- The visualizer reads audio levels only — nothing is recorded or sent
  anywhere. The optional microphone mode analyses sound levels on the
  device and discards the samples.

## Permissions

| Permission | Why |
| --- | --- |
| Internet | Fetch lyrics; translate lyrics if enabled |
| Notification access | Detect which song is playing |
| Notifications | The "Do you want to use Now Playing?" prompt |
| Microphone + audio settings | Audio visualizer levels (nothing is recorded) |

No contacts, files, location, SMS, or accessibility access.

## Android Auto setup

Because this app is sideloaded, Android Auto needs developer mode enabled:

1. Install the APK and grant notification access.
2. Open Android Auto settings and tap **Version** about 10 times to unlock
   developer mode.
3. In the ⋮ menu → **Developer settings**, enable **Unknown sources**.
4. Now Playing should appear in the car's media apps.

## Building

No Gradle — the app is plain Java plus a WebView UI, built with the Android
SDK command-line tools:

```sh
# Point SDK in build.sh at your Android SDK (build-tools 34, platform 33)
./build.sh
```

The script compiles resources with `aapt2`, compiles with `javac`, dexes
with `d8`, and signs the APK. On first run it generates a signing keystore
locally — keep it safe, since updates must be signed with the same key.
Never commit the keystore or its password.

## Notes

- Package: `com.nowplaying.glass` · Min SDK 21 · Target SDK 33
- Lyrics are provided by LRCLIB and belong to their respective owners.
- This is a personal project, built for one phone and one car.

## What's new in 1.7

- **Xiaomi Hyper Island (beta, untested)** — the pill notification carries a
  HyperOS Focus Notification payload on Xiaomi/Redmi/POCO phones. We still
  don't have a Xiaomi tester, so this is unverified — please try it and
  report back.
- **Home screen widget** — cover, title, artist and current lyric line.
- **Fun extras** (sparkles icon) — karaoke duet colours, mood themes,
  shake to skip, party mode, TV mode, lyric quiz, daily lyric, watch lyric.
- **Advanced settings** — lyric size/spacing, visualizer height/speed,
  background glow, cover roundness, pill refresh rate and more.
- **Better translations and auto-lyrics** — repeated lines translate once,
  syllable-weighted auto timing, smarter song matching.
- Lyric share cards, per-song sync offset, offline lyric cache, AOD lyric
  line, romanization, sleep timer, listening stats, tap-a-word dictionary,
  hear-the-line speaker, drag-to-seek progress bar.
