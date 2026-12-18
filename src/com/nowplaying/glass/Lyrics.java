package com.nowplaying.glass;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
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

    /** Next lyric line after the current one, or "" if unknown. */
    static synchronized String nextLine(String key, long positionMs) {
        List<Object[]> lines = CACHE.get(key);
        if (lines == null || lines.isEmpty()) return "";
        for (Object[] line : lines) {
            if ((Long) line[0] > positionMs) return (String) line[1];
        }
        return "";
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
    static void fetch(final Context ctx, final String key, final String title, final String artist,
                      final String album, final long durationSec, final Callback cb) {
        synchronized (Lyrics.class) {
            if (CACHE.containsKey(key) || FETCHING.contains(key)) return;
            FETCHING.add(key);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<Object[]> lines = loadCache(ctx, key);
                if (lines.isEmpty()) {
                    try {
                        lines = lookup(title, artist, album, durationSec);
                    } catch (Exception ignored) {
                    }
                    if (!lines.isEmpty()) saveCache(ctx, key, lines);
                }
                synchronized (Lyrics.class) {
                    CACHE.put(key, lines);
                    FETCHING.remove(key);
                }
                if (cb != null) cb.onLyricsReady(key);
            }
        }, "np-lyrics").start();
    }

    // ----- offline file cache (cacheDir/lyrics, ~60 songs, oldest pruned) -----
    private static File cacheFile(Context ctx, String key) {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            File dir = new File(ctx.getCacheDir(), "lyrics");
            if (!dir.exists()) dir.mkdirs();
            return new File(dir, hex + ".txt");
        } catch (Exception e) {
            return null;
        }
    }

    private static List<Object[]> loadCache(Context ctx, String key) {
        List<Object[]> lines = new ArrayList<>();
        if (ctx == null) return lines;
        try {
            File f = cacheFile(ctx, key);
            if (f == null || !f.exists()) return lines;
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String raw;
            while ((raw = r.readLine()) != null) {
                int tab = raw.indexOf('\t');
                if (tab <= 0) continue;
                lines.add(new Object[]{Long.parseLong(raw.substring(0, tab)),
                        raw.substring(tab + 1)});
            }
            r.close();
            f.setLastModified(System.currentTimeMillis());
        } catch (Exception ignored) {
            lines.clear();
        }
        return lines;
    }

    private static void saveCache(Context ctx, String key, List<Object[]> lines) {
        if (ctx == null) return;
        try {
            File f = cacheFile(ctx, key);
            if (f == null) return;
            FileOutputStream out = new FileOutputStream(f);
            for (Object[] line : lines) {
                String text = ((String) line[1]).replace('\n', ' ').replace('\t', ' ');
                out.write((line[0] + "\t" + text + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            out.close();
            File[] files = f.getParentFile().listFiles();
            if (files != null && files.length > 60) {
                java.util.Arrays.sort(files,
                        (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                for (int i = 0; i < files.length - 60; i++) files[i].delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static List<Object[]> lookup(String title, String artist, String album,
                                         long durationSec) throws Exception {
        StringBuilder q = new StringBuilder("https://lrclib.net/api/get?")
                .append("track_name=").append(enc(title))
                .append("&artist_name=").append(enc(artist));
        if (album != null && !album.isEmpty()) q.append("&album_name=").append(enc(album));
        if (durationSec > 0) q.append("&duration=").append(durationSec);
        JSONObject j = getJsonObject(q.toString());
        if (j != null && durationSec > 0 && j.optLong("duration", 0) > 0
                && Math.abs(j.optLong("duration", 0) - durationSec) > 25) {
            j = null; // wrong version of the song
        }
        List<Object[]> lines = parse(j, durationSec);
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
            String plain = item.optString("plainLyrics", "");
            if (synced.isEmpty() && plain.isEmpty()) continue;
            long diff = Math.abs(item.optLong("duration", 0) - durationSec)
                    + (synced.isEmpty() ? 1000 : 0); // synced strongly preferred
            if (diff < bestDiff) {
                bestDiff = diff;
                best = item;
            }
        }
        return parse(best, durationSec);
    }

    private static List<Object[]> parse(JSONObject j, long durationSec) {
        List<Object[]> lines = new ArrayList<>();
        if (j == null) return lines;
        if (j.optBoolean("instrumental", false)) {
            lines.add(new Object[]{0L, "♪ Instrumental"});
            return lines;
        }
        String synced = j.optString("syncedLyrics", "");
        if (synced.isEmpty()) {
            // Plain lyrics only: spread lines across the song by syllable
            // weight so the pill still shows roughly the right line.
            String plain = j.optString("plainLyrics", "");
            if (plain.isEmpty()) return lines;
            List<String> texts = new ArrayList<>();
            List<Double> weights = new ArrayList<>();
            double gap = 0, total = 0;
            for (String rawLine : plain.split("\n")) {
                String text = rawLine.trim();
                if (text.isEmpty() || (text.startsWith("[") && text.endsWith("]"))) {
                    gap += 1;
                    continue;
                }
                double w = 2 + gap * 6;
                for (String word : text.split("\\s+")) {
                    int syl = 0;
                    boolean inVowel = false;
                    for (char ch : word.toLowerCase().toCharArray()) {
                        boolean vowel = "aeiouyæøå".indexOf(ch) >= 0;
                        if (vowel && !inVowel) syl++;
                        inVowel = vowel;
                    }
                    w += Math.max(1, syl);
                }
                texts.add(text);
                weights.add(w);
                total += w;
                gap = 0;
            }
            if (texts.isEmpty() || total <= 0) return lines;
            long dur = durationSec > 30 ? durationSec : texts.size() * 4L + 20;
            double start = Math.min(15, Math.max(4, dur * 0.07));
            double end = dur - Math.min(12, Math.max(3, dur * 0.04));
            double t = start;
            for (int i = 0; i < texts.size(); i++) {
                lines.add(new Object[]{(long) (t * 1000), texts.get(i)});
                t += (end - start) * weights.get(i) / total;
            }
            return lines;
        }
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
