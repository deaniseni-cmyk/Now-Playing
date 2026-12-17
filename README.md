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
- **Android Auto** — appears as a media app in the car, mirroring the playing
  song with synced lyrics in the playback queue. Tap a line to seek to it;
  play, pause, skip, and seek are forwarded to the source app.
- **Ambient design** — album-art-driven background, audio visualizer, Inter
  typeface, and Ambient / Mini / Widget layouts.

## How it works

- A notification-listener service reads the active media session (title,
  artist, album, artwork, position) from the playing app.
- Lyrics are fetched from [LRCLIB](https://lrclib.net) using only the song
  title and artist.
- If translation is enabled, lyric text is sent to Google Translate
  (MyMemory as a fallback) and cached on the device.
- The visualizer reads audio output levels only — nothing is recorded or
  sent anywhere.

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
