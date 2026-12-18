package com.nowplaying.glass;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native synced-lyrics lookup (LRCLIB) for the Now Bar pill, which has to
 * work while the WebView UI is in the background. Results are cached per
 * song for the life of the process; an empty list means "no synced lyrics".
 */
final class Lyrics {
    interface Callback {
        void onLyricsReady(String key);
    }

    private static final Pattern LRC_TIME =
            Pattern.compile("\\[(\\d+):(\\d+)(?:[.:](\\d+))?\\]");
    private static final Map<String, List<Object[]>> CACHE = new HashMap<>();
    private static final Set<String> FETCHING = new HashSet<>();

    private Lyrics() {
    }

    /** Current lyric line for a song at a position, or "" if unknown. */
    static synchronized String currentLine(String key, long positionMs) {
        List<Object[]> lines = CACHE.get(key);
        if (lines == null || lines.isEmpty()) return "";
        String current = "";
        for (Object[] line : lines) {
            long at = (Long) line[0];
            if (at <= positionMs) current = (String) line[1];
            else break;
        }
        return current;
    }

    static synchronized boolean has(String key) {
        return CACHE.containsKey(key);
    }

    /** Start time (seconds) of each lyric line, for progress segments. */
    static synchronized List<Long> lineTimesSec(String key) {
        List<Long> times = new ArrayList<>();
        List<Object[]> lines = CACHE.get(key);
        if (lines == null) return times;
        for (Object[] line : lines) times.add((Long) line[0] / 1000L);
        return times;
    }

    /** Fetches synced lyrics once per song, then calls back (any thread). */
    static void fetch(final String key, final String title, final String artist,
                      final String album, final long durationSec, final Callback cb) {
        synchronized (Lyrics.class) {
            if (CACHE.containsKey(key) || FETCHING.contains(key)) return;
            FETCHING.add(key);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<Object[]> lines = new ArrayList<>();
                try {
                    lines = lookup(title, artist, album, durationSec);
                } catch (Exception ignored) {
                }
                synchronized (Lyrics.class) {
                    CACHE.put(key, lines);
                    FETCHING.remove(key);
                }
                if (cb != null) cb.onLyricsReady(key);
            }
        }, "np-lyrics").start();
    }

    private static List<Object[]> lookup(String title, String artist, String album,
                                         long durationSec) throws Exception {
        StringBuilder q = new StringBuilder("https://lrclib.net/api/get?")
                .append("track_name=").append(enc(title))
                .append("&artist_name=").append(enc(artist));
        if (album != null && !album.isEmpty()) q.append("&album_name=").append(enc(album));
        if (durationSec > 0) q.append("&duration=").append(durationSec);
        JSONObject j = getJsonObject(q.toString());
        List<Object[]> lines = parse(j);
        if (!lines.isEmpty()) return lines;

        // Fall back to search and pick the synced result closest in duration.
        String search = "https://lrclib.net/api/search?track_name=" + enc(title)
                + "&artist_name=" + enc(artist);
        JSONArray results = getJsonArray(search);
        if (results == null) return lines;
        JSONObject best = null;
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.optJSONObject(i);
            if (item == null) continue;
            String synced = item.optString("syncedLyrics", "");
            if (synced.isEmpty()) continue;
            long diff = Math.abs(item.optLong("duration", 0) - durationSec);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = item;
            }
        }
        return parse(best);
    }

    private static List<Object[]> parse(JSONObject j) {
        List<Object[]> lines = new ArrayList<>();
        if (j == null) return lines;
        if (j.optBoolean("instrumental", false)) {
            lines.add(new Object[]{0L, "♪ Instrumental"});
            return lines;
        }
        String synced = j.optString("syncedLyrics", "");
        if (synced.isEmpty()) return lines;
        for (String raw : synced.split("\n")) {
            Matcher m = LRC_TIME.matcher(raw);
            List<Long> times = new ArrayList<>();
            int end = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                String frac = m.group(3);
                long ms = 0;
                if (frac != null) {
                    ms = Long.parseLong(frac) * (frac.length() == 2 ? 10 : 1);
                }
                times.add((min * 60 + sec) * 1000 + ms);
                end = m.end();
            }
            if (times.isEmpty()) continue;
            String text = raw.substring(end).trim();
            // Strip enhanced-LRC word tags like <00:12.34>.
            text = text.replaceAll("<\\d+:\\d+(?:[.:]\\d+)?>", "").trim();
            for (long at : times) lines.add(new Object[]{at, text});
        }
        lines.sort((a, b) -> Long.compare((Long) a[0], (Long) b[0]));
        return lines;
    }

    private static JSONObject getJsonObject(String url) {
        try {
            String body = get(url);
            return body == null ? null : new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray getJsonArray(String url) {
        try {
            String body = get(url);
            return body == null ? null : new JSONArray(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(6000);
        conn.setRequestProperty("User-Agent", "NowPlaying/1.6 (personal app)");
        try {
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            reader.close();
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }
}
