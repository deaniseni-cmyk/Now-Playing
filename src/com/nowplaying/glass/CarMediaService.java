package com.nowplaying.glass;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.media.MediaBrowserService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Android Auto support.
 *
 * Android Auto doesn't allow custom screens for an app like this, so Now
 * Playing presents itself as a media app: it mirrors whatever song is
 * playing in Spotify / YouTube Music / etc. (title, artist, artwork,
 * position), forwards the car's play/pause/next/previous/seek controls to
 * that app, and puts the synced lyrics in the playback queue so they can be
 * read in the car. The current lyric line is highlighted in the queue and
 * shown as the track description; tapping a line jumps the song to it.
 */
public class CarMediaService extends MediaBrowserService {
    private static final String ROOT_ID = "root";
    private static final long ACTIONS =
            PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SEEK_TO
                    | PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM
                    | PlaybackState.ACTION_STOP;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaSession session;

    private String currentKey = "";
    private String browseTitle = "Nothing playing";
    private String browseSubtitle = "Start music in any app";
    private Bitmap browseArt = null;
    private int lastLyricIndex = -2;
    private volatile List<long[]> lyricTimes = Collections.emptyList(); // [millis]
    private volatile List<String> lyricLines = Collections.emptyList();

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            update();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        session = new MediaSession(this, "NowPlayingCar");
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                MediaController c = pick();
                if (c != null) c.getTransportControls().play();
                session.setActive(true);
            }

            @Override
            public void onPause() {
                MediaController c = pick();
                if (c != null) c.getTransportControls().pause();
            }

            @Override
            public void onStop() {
                MediaController c = pick();
                if (c != null) c.getTransportControls().pause();
            }

            @Override
            public void onSkipToNext() {
                MediaController c = pick();
                if (c != null) c.getTransportControls().skipToNext();
            }

            @Override
            public void onSkipToPrevious() {
                MediaController c = pick();
                if (c != null) c.getTransportControls().skipToPrevious();
            }

            @Override
            public void onSeekTo(long pos) {
                MediaController c = pick();
                if (c != null) c.getTransportControls().seekTo(pos);
            }

            @Override
            public void onSkipToQueueItem(long id) {
                List<long[]> times = lyricTimes;
                MediaController c = pick();
                if (c != null && id >= 0 && id < times.size()) {
                    c.getTransportControls().seekTo(times.get((int) id)[0]);
                    c.getTransportControls().play();
                }
            }

            @Override
            public void onPlayFromMediaId(String mediaId, Bundle extras) {
                onPlay();
            }

            @Override
            public void onPlayFromSearch(String query, Bundle extras) {
                onPlay();
            }
        });
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setActive(true);
        setSessionToken(session.getSessionToken());
        handler.post(poll);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(poll);
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        super.onDestroy();
    }

    // ---------- browsing (what Android Auto lists) ----------

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        return new BrowserRoot(ROOT_ID, null);
    }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowser.MediaItem>> result) {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        if (ROOT_ID.equals(parentId)) {
            MediaDescription.Builder desc = new MediaDescription.Builder()
                    .setMediaId("nowplaying")
                    .setTitle(browseTitle)
                    .setSubtitle(browseSubtitle);
            if (browseArt != null) desc.setIconBitmap(browseArt);
            items.add(new MediaBrowser.MediaItem(
                    desc.build(), MediaBrowser.MediaItem.FLAG_PLAYABLE));
        }
        result.sendResult(items);
    }

    // ---------- mirroring the real player ----------

    private boolean hasAccess() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
    }

    private MediaController pick() {
        if (!hasAccess()) return null;
        try {
            android.media.session.MediaSessionManager msm =
                    (android.media.session.MediaSessionManager)
                            getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            MediaController fallback = null;
            for (MediaController c : msm.getActiveSessions(
                    new ComponentName(this, MediaListener.class))) {
                if (getPackageName().equals(c.getPackageName())) continue; // not ourselves
                if (c.getMetadata() == null) continue;
                PlaybackState state = c.getPlaybackState();
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                    return c;
                }
                if (fallback == null) fallback = c;
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(MediaMetadata md, String key) {
        String v = md.getString(key);
        return v == null ? "" : v;
    }

    private void update() {
        try {
            MediaController controller = pick();
            if (controller == null) {
                if (!currentKey.isEmpty()) {
                    currentKey = "";
                    lyricTimes = Collections.emptyList();
                    lyricLines = Collections.emptyList();
                    lastLyricIndex = -2;
                    session.setQueue(null);
                }
                browseTitle = "Nothing playing";
                browseSubtitle = hasAccess()
                        ? "Start music in any app"
                        : "Open Now Playing on your phone and grant media access";
                browseArt = null;
                session.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, browseTitle)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, browseSubtitle)
                        .build());
                session.setPlaybackState(new PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, 0, 0f)
                        .setActions(ACTIONS)
                        .build());
                return;
            }

            MediaMetadata md = controller.getMetadata();
            PlaybackState state = controller.getPlaybackState();
            String title = str(md, MediaMetadata.METADATA_KEY_TITLE);
            String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST);
            if (artist.isEmpty()) artist = str(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            String album = str(md, MediaMetadata.METADATA_KEY_ALBUM);
            long duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            String key = controller.getPackageName() + "|" + title + "|" + artist + "|" + album;

            boolean playing = state != null
                    && state.getState() == PlaybackState.STATE_PLAYING;
            long position = 0;
            float speed = 0f;
            if (state != null) {
                position = state.getPosition();
                speed = playing ? state.getPlaybackSpeed() : 0f;
                if (playing) {
                    position += (long) (speed * (SystemClock.elapsedRealtime()
                            - state.getLastPositionUpdateTime()));
                }
                position = Math.max(0, position);
            }

            if (!key.equals(currentKey)) {
                currentKey = key;
                lastLyricIndex = -2;
                lyricTimes = Collections.emptyList();
                lyricLines = Collections.emptyList();
                session.setQueue(null);
                browseTitle = title.isEmpty() ? "Now Playing" : title;
                browseSubtitle = artist;
                browseArt = scaledArt(md);
                notifyChildrenChanged(ROOT_ID);
                fetchLyrics(key, title, artist, album, duration);
            }

            int lyricIndex = lyricIndexAt(position);
            if (lyricIndex != lastLyricIndex) {
                lastLyricIndex = lyricIndex;
                String line = lyricIndex >= 0 && lyricIndex < lyricLines.size()
                        ? lyricLines.get(lyricIndex) : "";
                MediaMetadata.Builder meta = new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                        .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                                line.isEmpty() ? album : line)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, duration);
                Bitmap art = scaledArt(md);
                if (art != null) {
                    meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
                    meta.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art);
                }
                session.setMetadata(meta.build());
            }

            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(playing ? PlaybackState.STATE_PLAYING
                                    : PlaybackState.STATE_PAUSED,
                            position, speed, SystemClock.elapsedRealtime())
                    .setActions(ACTIONS)
                    .setActiveQueueItemId(lyricIndex)
                    .build());
            session.setActive(true);
        } catch (Exception ignored) {
        }
    }

    private Bitmap scaledArt(MediaMetadata md) {
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (art == null) return null;
        int max = Math.max(art.getWidth(), art.getHeight());
        if (max <= 512) return art;
        float scale = 512f / max;
        return Bitmap.createScaledBitmap(
                art, Math.round(art.getWidth() * scale),
                Math.round(art.getHeight() * scale), true);
    }

    private int lyricIndexAt(long positionMs) {
        List<long[]> times = lyricTimes;
        int index = -1;
        for (int i = 0; i < times.size(); i++) {
            if (times.get(i)[0] <= positionMs) index = i;
            else break;
        }
        return index;
    }

    // ---------- lyrics -> Android Auto queue ----------

    private void fetchLyrics(final String key, final String title, final String artist,
                             final String album, final long durationMs) {
        if (title.isEmpty() || artist.isEmpty()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String synced = null;
                    String plain = null;
                    boolean instrumental = false;
                    String url = "https://lrclib.net/api/get?artist_name=" + enc(artist)
                            + "&track_name=" + enc(title)
                            + (album.isEmpty() ? "" : "&album_name=" + enc(album))
                            + (durationMs > 0 ? "&duration=" + Math.round(durationMs / 1000.0) : "");
                    JSONObject json = getJsonObject(url);
                    if (json != null) {
                        synced = json.optString("syncedLyrics", null);
                        plain = json.optString("plainLyrics", null);
                        instrumental = json.optBoolean("instrumental", false);
                    }
                    if ((synced == null || synced.isEmpty())
                            && (plain == null || plain.isEmpty()) && !instrumental) {
                        String search = "https://lrclib.net/api/search?artist_name="
                                + enc(clean(artist)) + "&track_name=" + enc(clean(title));
                        JSONArray results = getJsonArray(search);
                        long bestDiff = Long.MAX_VALUE;
                        if (results != null) {
                            for (int i = 0; i < results.length(); i++) {
                                JSONObject item = results.optJSONObject(i);
                                if (item == null) continue;
                                String candidate = item.optString("syncedLyrics", null);
                                String candidatePlain = item.optString("plainLyrics", null);
                                boolean candidateInstrumental =
                                        item.optBoolean("instrumental", false);
                                if ((candidate == null || candidate.isEmpty())
                                        && (candidatePlain == null || candidatePlain.isEmpty())
                                        && !candidateInstrumental) continue;
                                long diff = Math.abs(item.optLong("duration", 0) * 1000L
                                        - durationMs);
                                // Prefer synced lyrics; among equals, closest duration.
                                boolean better = bestDiff == Long.MAX_VALUE
                                        || (candidate != null && !candidate.isEmpty()
                                                && (synced == null || synced.isEmpty()))
                                        || diff < bestDiff;
                                if (better) {
                                    bestDiff = diff;
                                    synced = candidate;
                                    plain = candidatePlain;
                                    instrumental = candidateInstrumental;
                                }
                            }
                        }
                    }
                    if (!key.equals(currentKey)) return;

                    List<long[]> times = new ArrayList<>();
                    List<String> lines = new ArrayList<>();
                    if (synced != null && !synced.isEmpty()) {
                        Pattern pattern = Pattern.compile(
                                "^\\[(\\d+):(\\d+(?:\\.\\d+)?)\\]\\s*(.*)$");
                        for (String raw : synced.split("\n")) {
                            Matcher m = pattern.matcher(raw.trim());
                            if (!m.matches()) continue;
                            String text = m.group(3)
                                    .replaceAll("<\\d+:\\d+(?:\\.\\d+)?>", "")
                                    .replaceAll("\\s+", " ")
                                    .trim();
                            if (text.isEmpty()) continue;
                            long ms = (long) ((Long.parseLong(m.group(1)) * 60
                                    + Double.parseDouble(m.group(2))) * 1000);
                            times.add(new long[]{ms});
                            lines.add(text);
                        }
                    } else if (plain != null && !plain.isEmpty()) {
                        // No synced lyrics: auto-generate timing across the song.
                        autoTimePlain(plain, durationMs, times, lines);
                    } else if (instrumental) {
                        times.add(new long[]{0});
                        lines.add("\u266a Instrumental \u266a");
                    }
                    if (lines.isEmpty() || !key.equals(currentKey)) return;

                    android.content.SharedPreferences prefs =
                            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE);
                    if (prefs.getBoolean("translateEnabled", true)) {
                        List<String> translated = translateLines(
                                lines, prefs.getString("translateLang", "da"));
                        if (translated != null && translated.size() == lines.size()) {
                            lines = translated;
                        }
                    }
                    if (!key.equals(currentKey)) return;
                    lyricTimes = times;
                    lyricLines = lines;

                    final List<MediaSession.QueueItem> queue = new ArrayList<>();
                    for (int i = 0; i < lines.size(); i++) {
                        long ms = times.get(i)[0];
                        String stamp = String.format(Locale.US, "%d:%02d",
                                ms / 60000, (ms / 1000) % 60);
                        MediaDescription desc = new MediaDescription.Builder()
                                .setMediaId(String.valueOf(i))
                                .setTitle(lines.get(i))
                                .setSubtitle(stamp)
                                .build();
                        queue.add(new MediaSession.QueueItem(desc, i));
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!key.equals(currentKey)) return;
                            session.setQueueTitle("Lyrics");
                            session.setQueue(queue);
                            lastLyricIndex = -2; // refresh description line
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        }).start();
    }

    private static void autoTimePlain(String text, long durationMs,
                                      List<long[]> times, List<String> lines) {
        List<String> items = new ArrayList<>();
        List<Integer> gaps = new ArrayList<>();
        int gap = 0;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                gap++;
                continue;
            }
            items.add(line);
            gaps.add(gap);
            gap = 0;
        }
        if (items.isEmpty()) return;
        long dur = durationMs;
        if (dur < 30000) dur = items.size() * 4000L + 20000L;
        double start = Math.min(12000, dur * 0.06);
        double end = dur * 0.96;
        double total = 0;
        double[] weights = new double[items.size()];
        for (int i = 0; i < items.size(); i++) {
            weights[i] = items.get(i).length() + 10 + gaps.get(i) * 22;
            total += weights[i];
        }
        double t = start;
        for (int i = 0; i < items.size(); i++) {
            times.add(new long[]{(long) t});
            lines.add(items.get(i));
            t += (end - start) * weights[i] / total;
        }
    }

    private List<String> translateLines(List<String> lines, String lang) {
        try {
            List<List<String>> chunks = new ArrayList<>();
            List<String> cur = new ArrayList<>();
            int curLen = 0;
            for (String line : lines) {
                if (curLen + line.length() > 420 && !cur.isEmpty()) {
                    chunks.add(cur);
                    cur = new ArrayList<>();
                    curLen = 0;
                }
                cur.add(line);
                curLen += line.length() + 1;
            }
            if (!cur.isEmpty()) chunks.add(cur);
            List<String> out = new ArrayList<>();
            for (List<String> chunk : chunks) {
                StringBuilder joined = new StringBuilder();
                for (int i = 0; i < chunk.size(); i++) {
                    if (i > 0) joined.append('\n');
                    joined.append(chunk.get(i));
                }
                String txt = translateChunk(joined.toString(), lang);
                if (txt == null) return null;
                String[] parts = txt.split("\n", -1);
                if (parts.length != chunk.size()) return null;
                for (String part : parts) out.add(part.trim());
            }
            StringBuilder a = new StringBuilder();
            StringBuilder b = new StringBuilder();
            for (String l : lines) a.append(l).append(' ');
            for (String l : out) b.append(l).append(' ');
            if (a.toString().equalsIgnoreCase(b.toString())) return null;
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private String translateChunk(String text, String lang) {
        try {
            String body = get("https://translate.googleapis.com/translate_a/single"
                    + "?client=gtx&sl=auto&tl=" + lang + "&dt=t&q=" + enc(text));
            if (body != null) {
                JSONArray root = new JSONArray(body);
                String detected = root.optString(2, "");
                if (detected.startsWith(lang)) return null;
                JSONArray segments = root.optJSONArray(0);
                if (segments != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < segments.length(); i++) {
                        JSONArray seg = segments.optJSONArray(i);
                        if (seg != null) sb.append(seg.optString(0, ""));
                    }
                    if (sb.length() > 0) return sb.toString();
                }
            }
        } catch (Exception ignored) {
        }
        try {
            JSONObject json = getJsonObject("https://api.mymemory.translated.net/get?q="
                    + enc(text) + "&langpair=autodetect|" + lang);
            if (json != null) {
                JSONObject data = json.optJSONObject("responseData");
                String txt = data == null ? null : data.optString("translatedText", null);
                if (txt != null && !txt.toUpperCase(Locale.US).contains("MYMEMORY WARNING")
                        && !txt.toUpperCase(Locale.US).contains("QUERY LENGTH LIMIT")) {
                    return txt;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String clean(String s) {
        return s.replaceAll("(?i)\\s*[\\(\\[][^)\\]]*(feat\\.?|with|remaster|live|edit|version)"
                + "[^)\\]]*[\\)\\]]", "").trim();
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private JSONObject getJsonObject(String url) {
        String body = get(url);
        if (body == null) return null;
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private JSONArray getJsonArray(String url) {
        String body = get(url);
        if (body == null) return null;
        try {
            return new JSONArray(body);
        } catch (Exception e) {
            return null;
        }
    }

    private String get(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "Now Playing (Android)");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
