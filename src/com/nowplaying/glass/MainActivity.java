package com.nowplaying.glass;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.speech.tts.TextToSpeech;
import android.media.MediaMetadata;
import android.media.audiofx.Visualizer;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    /** True while Now Playing is on screen; the song prompt checks this. */
    static volatile boolean foreground = false;

    private Visualizer viz;
    private WebView web;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private SensorManager sensorManager;
    private SensorEventListener shakeListener;
    private long lastShakeAt = 0L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String artSentFor = "";
    private int emptyPushes = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            push();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        setContentView(web);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        cancelPrompt();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        cancelPrompt();
        // Opening the app un-hides the pill for the current song.
        getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                .edit().remove("nowBarHiddenKey").apply();
        handler.removeCallbacks(tick);
        handler.post(tick);
        if (getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                .getBoolean("shakeEnabled", false)) startShake();
        requestMissingPermissions();
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                == PackageManager.PERMISSION_GRANTED) {
            startViz();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        handler.removeCallbacks(tick);
        stopViz();
        stopShake();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(5894);
        }
    }

    private void cancelPrompt() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(MediaListener.PROMPT_ID);
    }

    private void requestMissingPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.RECORD_AUDIO");
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 7);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                == PackageManager.PERMISSION_GRANTED) {
            startViz();
        }
    }

    // ---------- visualizer ----------

    private void startViz() {
        if (viz != null) return;
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            viz = new Visualizer(0);
            viz.setCaptureSize(Math.min(1024, Visualizer.getCaptureSizeRange()[1]));
            viz.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer visualizer, byte[] waveform, int rate) {
                }

                @Override
                public void onFftDataCapture(Visualizer visualizer, byte[] fft, int rate) {
                    if (MicService.fresh()) {
                        float[] lv = MicService.levels;
                        StringBuilder cb = new StringBuilder("[");
                        for (int i = 0; i < 40; i++) {
                            cb.append(String.format(Locale.US, "%.3f",
                                    lv[Math.min(lv.length - 1, i)]));
                            if (i < 39) cb.append(',');
                        }
                        cb.append(']');
                        final String cjs = "window.onFft&&window.onFft(" + cb + ")";
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (web != null) web.evaluateJavascript(cjs, null);
                            }
                        });
                        return;
                    }
                    int bins = fft.length / 2;
                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 0; i < 40; i++) {
                        int from = (int) (Math.pow(i / 40.0, 2.2) * bins * 0.42) + 1;
                        int to = (int) (Math.pow((i + 1) / 40.0, 2.2) * bins * 0.42) + 1;
                        if (to <= from) to = from + 1;
                        double max = 0.0;
                        for (int k = from; k < to && k * 2 + 1 < fft.length; k++) {
                            max = Math.max(max, Math.hypot(fft[k * 2], fft[k * 2 + 1]));
                        }
                        sb.append(String.format(Locale.US, "%.3f",
                                Math.min(1.0, Math.sqrt(max / 110.0))));
                        if (i < 39) sb.append(',');
                    }
                    sb.append(']');
                    final String js = "window.onFft&&window.onFft(" + sb + ")";
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (web != null) web.evaluateJavascript(js, null);
                        }
                    });
                }
            }, Math.min(Visualizer.getMaxCaptureRate() / 2, 30000), false, true);
            viz.setEnabled(true);
        } catch (Throwable t) {
            stopViz();
        }
    }

    private void stopViz() {
        try {
            if (viz != null) {
                viz.setEnabled(false);
                viz.release();
            }
        } catch (Throwable ignored) {
        }
        viz = null;
    }

    // ---------- hear the line (TTS) + shake to skip ----------

    private void speakLine(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (tts == null) {
                    tts = new TextToSpeech(MainActivity.this,
                            new TextToSpeech.OnInitListener() {
                                @Override
                                public void onInit(int status) {
                                    ttsReady = status == TextToSpeech.SUCCESS;
                                    if (ttsReady) speakNow(text);
                                }
                            });
                } else if (ttsReady) {
                    speakNow(text);
                }
            }
        });
    }

    private void speakNow(String text) {
        try {
            tts.setLanguage(localeFor(text));
            tts.setSpeechRate(0.75f);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "lyric-line");
        } catch (Exception ignored) {
        }
    }

    /** Guess a TTS language from the script the line is written in. */
    private static Locale localeFor(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0xAC00 && c <= 0xD7AF) return Locale.KOREAN;
            if ((c >= 0x3040 && c <= 0x30FF)) return Locale.JAPANESE;
            if (c >= 0x4E00 && c <= 0x9FFF) return Locale.CHINESE;
            if (c >= 0x0400 && c <= 0x04FF) return new Locale("ru");
            if (c >= 0x0600 && c <= 0x06FF) return new Locale("ar");
            if (c >= 0x0590 && c <= 0x05FF) return new Locale("he");
            if (c >= 0x0370 && c <= 0x03FF) return new Locale("el");
            if (c >= 0x0E00 && c <= 0x0E7F) return new Locale("th");
            if (c >= 0x0900 && c <= 0x097F) return new Locale("hi");
        }
        return Locale.getDefault();
    }

    private void startShake() {
        if (shakeListener != null) return;
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sensorManager == null) return;
        Sensor accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null) return;
        shakeListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent e) {
                float x = e.values[0], y = e.values[1], z = e.values[2];
                double g = Math.sqrt(x * x + y * y + z * z)
                        / SensorManager.GRAVITY_EARTH;
                long now = System.currentTimeMillis();
                if (g > 2.4 && now - lastShakeAt > 1400L) {
                    lastShakeAt = now;
                    if (web != null) {
                        web.evaluateJavascript(
                                "window.onShake&&window.onShake()", null);
                    }
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };
        sensorManager.registerListener(shakeListener, accel,
                SensorManager.SENSOR_DELAY_GAME);
    }

    private void stopShake() {
        try {
            if (sensorManager != null && shakeListener != null) {
                sensorManager.unregisterListener(shakeListener);
            }
        } catch (Exception ignored) {
        }
        shakeListener = null;
    }

    // ---------- media session ----------

    boolean hasAccess() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
    }

    /** Seek every real media session (the playing one is the one that hears it). */
    void seekAll(long targetMs) {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            for (MediaController c : msm.getActiveSessions(
                    new ComponentName(this, MediaListener.class))) {
                if (getPackageName().equals(c.getPackageName())) continue;
                if (c.getMetadata() == null) continue;
                PlaybackState state = c.getPlaybackState();
                if (state == null) continue;
                int st = state.getState();
                if (st == PlaybackState.STATE_PLAYING
                        || st == PlaybackState.STATE_PAUSED
                        || st == PlaybackState.STATE_BUFFERING) {
                    try {
                        c.getTransportControls().seekTo(targetMs);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    MediaController pick() {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            MediaController fallback = null;
            for (MediaController c : msm.getActiveSessions(
                    new ComponentName(this, MediaListener.class))) {
                if (getPackageName().equals(c.getPackageName())) continue; // not our car session
                if (c.getMetadata() == null) continue;
                if (str(c.getMetadata(), MediaMetadata.METADATA_KEY_TITLE).isEmpty()) continue;
                PlaybackState state = c.getPlaybackState();
                if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                        || state.getState() == PlaybackState.STATE_BUFFERING)) {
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

    private void push() {
        try {
            JSONObject o = new JSONObject();
            boolean access = hasAccess();
            o.put("access", access);
            MediaController diagC = access ? pick() : null;
            o.put("diag", "access=" + access + " session=" + (diagC != null)
                    + " pkg=" + (diagC == null ? "-" : diagC.getPackageName())
                    + " actions=" + (diagC == null || diagC.getPlaybackState() == null
                            ? -1 : diagC.getPlaybackState().getActions()));
            MediaController controller = access ? pick() : null;
            if (controller != null) {
                MediaMetadata md = controller.getMetadata();
                PlaybackState state = controller.getPlaybackState();
                String pkg = controller.getPackageName();
                String title = str(md, MediaMetadata.METADATA_KEY_TITLE);
                String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST);
                if (artist.isEmpty()) artist = str(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                String album = str(md, MediaMetadata.METADATA_KEY_ALBUM);
                String key = pkg + "|" + title + "|" + artist + "|" + album;
                o.put("key", key);
                o.put("pkg", pkg);
                o.put("title", title);
                o.put("artist", artist);
                o.put("album", album);
                o.put("duration", md.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000.0);

                boolean playing = false;
                double position = 0.0;
                if (state != null) {
                    playing = state.getState() == PlaybackState.STATE_PLAYING
                            || state.getState() == PlaybackState.STATE_BUFFERING;
                    long pos = state.getPosition();
                    if (playing) {
                        pos += (long) (state.getPlaybackSpeed()
                                * (SystemClock.elapsedRealtime()
                                        - state.getLastPositionUpdateTime()));
                    }
                    position = Math.max(0L, pos) / 1000.0;
                }
                o.put("playing", playing);
                o.put("position", position);

                if (!key.equals(artSentFor)) {
                    Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                    if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                    if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                    if (art != null) {
                        int w = art.getWidth();
                        int h = art.getHeight();
                        float scale = Math.min(1.0f, 640f / Math.max(w, h));
                        if (scale < 1.0f) {
                            art = Bitmap.createScaledBitmap(
                                    art, Math.round(w * scale), Math.round(h * scale), true);
                        }
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        art.compress(Bitmap.CompressFormat.JPEG, 88, out);
                        o.put("art", "data:image/jpeg;base64,"
                                + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
                    }
                    artSentFor = key;
                }
            }
            SharedPreferences prefs = getSharedPreferences(MediaListener.PREFS, MODE_PRIVATE);
            if (controller != null) emptyPushes = 0;
            if (controller != null && o.has("key")) {
                // Remember the last song so a paused/killed Spotify session
                // still shows the track instead of "Nothing playing".
                try {
                    JSONObject save = new JSONObject(o.toString());
                    save.put("playing", false);
                    if (!save.has("art")) {
                        String oldArt = prefs.getString("lastTrackArt", "");
                        if (!oldArt.isEmpty()) save.put("art", oldArt);
                    } else {
                        prefs.edit().putString("lastTrackArt", save.getString("art")).apply();
                    }
                    prefs.edit().putString("lastTrack", save.toString()).apply();
                } catch (Exception ignored) {
                }
            } else if (++emptyPushes >= 3) {
                String last = prefs.getString("lastTrack", "");
                if (last.isEmpty()) last = prefs.getString("lastNotifTrack", "");
                if (!last.isEmpty()) {
                    try {
                        JSONObject restored = new JSONObject(last);
                        restored.put("access", true);
                        restored.put("playing", false);
                        o = restored;
                    } catch (Exception ignored) {
                    }
                }
            }
            if (web != null) {
                web.evaluateJavascript("window.onNative&&window.onNative(" + o + ")", null);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- JS bridge ----------

    class Bridge {
        @JavascriptInterface
        public boolean hasAccess() {
            return MainActivity.this.hasAccess();
        }

        @JavascriptInterface
        public void openAccess() {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        }

        @JavascriptInterface
        public boolean addWidget() {
            try {
                if (Build.VERSION.SDK_INT < 26) return false;
                android.appwidget.AppWidgetManager awm =
                        android.appwidget.AppWidgetManager.getInstance(MainActivity.this);
                if (awm == null || !awm.isRequestPinAppWidgetSupported()) return false;
                ComponentName provider = new ComponentName(
                        MainActivity.this, NowWidget.class);
                return awm.requestPinAppWidget(provider, null, null);
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void setPillSpeed(final int ms) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putInt("pillSpeedMs", Math.max(300, Math.min(5000, ms))).apply();
        }

        @JavascriptInterface
        public void setPromptEnabled(final boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("promptEnabled", enabled)
                    .apply();
            if (!enabled) handler.post(new Runnable() {
                @Override
                public void run() {
                    cancelPrompt();
                }
            });
        }

        @JavascriptInterface
        public void setNowBarEnabled(final boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("nowBarEnabled", enabled)
                    .apply();
            if (!enabled) handler.post(new Runnable() {
                @Override
                public void run() {
                    NotificationManager nm = (NotificationManager)
                            getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.cancel(NowBar.NOTIF_ID);
                }
            });
        }

        @JavascriptInterface
        public void setMicBarsEnabled(final boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("micBarsEnabled", enabled)
                    .apply();
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (enabled) {
                        if (MicService.running) return;
                        if (checkSelfPermission(
                                "android.permission.RECORD_AUDIO")
                                != PackageManager.PERMISSION_GRANTED) {
                            requestMissingPermissions();
                            return;
                        }
                        Intent service = new Intent(MainActivity.this,
                                MicService.class);
                        if (Build.VERSION.SDK_INT >= 26) {
                            startForegroundService(service);
                        } else {
                            startService(service);
                        }
                    } else {
                        stopService(new Intent(MainActivity.this,
                                MicService.class));
                    }
                }
            });
        }

        @JavascriptInterface
        public void setLyricsTranslation(boolean enabled, String lang) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("translateEnabled", enabled)
                    .putString("translateLang", lang == null ? "da" : lang)
                    .apply();
        }

        @JavascriptInterface
        public void setSyncOffset(String key, double seconds) {
            if (key == null || key.isEmpty()) return;
            SharedPreferences.Editor e = getSharedPreferences(
                    MediaListener.PREFS, Context.MODE_PRIVATE).edit();
            if (Math.abs(seconds) < 0.05) e.remove("offset:" + key);
            else e.putFloat("offset:" + key, (float) seconds);
            e.apply();
        }

        @JavascriptInterface
        public void setAodEnabled(boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("aodEnabled", enabled).apply();
            if (!enabled) {
                NotificationManager nm = (NotificationManager)
                        getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(4206);
            }
        }

        /** mode: "off", minutes as number string, or "end" (end of song). */
        @JavascriptInterface
        public void setSleepTimer(String mode, String currentKey) {
            SharedPreferences.Editor e = getSharedPreferences(
                    MediaListener.PREFS, Context.MODE_PRIVATE).edit();
            e.remove("sleepAtMs").remove("sleepEndKey");
            if ("end".equals(mode) && currentKey != null && !currentKey.isEmpty()) {
                e.putString("sleepEndKey", currentKey);
            } else if (mode != null && !"off".equals(mode)) {
                try {
                    long minutes = Long.parseLong(mode);
                    if (minutes > 0) {
                        e.putLong("sleepAtMs",
                                System.currentTimeMillis() + minutes * 60000L);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            e.apply();
        }

        /** Seconds left, -1 = end-of-song mode, 0 = off. */
        @JavascriptInterface
        public long getSleepRemainingSec() {
            SharedPreferences prefs = getSharedPreferences(
                    MediaListener.PREFS, Context.MODE_PRIVATE);
            long at = prefs.getLong("sleepAtMs", 0L);
            if (at > 0) {
                return Math.max(0L, (at - System.currentTimeMillis()) / 1000L);
            }
            return prefs.getString("sleepEndKey", "").isEmpty() ? 0L : -1L;
        }

        /** Saves a lyric card image and opens the Android share chooser. */
        @JavascriptInterface
        public void shareImage(final String base64) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (bmp == null) return;
                        String name = "nowplaying-lyric-"
                                + System.currentTimeMillis() + ".jpg";
                        Uri uri = null;
                        if (Build.VERSION.SDK_INT >= 29) {
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                                    "Pictures/NowPlaying");
                            uri = getContentResolver().insert(
                                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                            if (uri != null) {
                                java.io.OutputStream out =
                                        getContentResolver().openOutputStream(uri);
                                if (out != null) {
                                    bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
                                    out.close();
                                }
                            }
                        } else {
                            String path = MediaStore.Images.Media.insertImage(
                                    getContentResolver(), bmp, name,
                                    "Lyric card from Now Playing");
                            if (path != null) uri = Uri.parse(path);
                        }
                        if (uri == null) return;
                        Intent share = new Intent(Intent.ACTION_SEND);
                        share.setType("image/jpeg");
                        share.putExtra(Intent.EXTRA_STREAM, uri);
                        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(share, "Share lyric card"));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void speakLine(String text) {
            MainActivity.this.speakLine(text);
        }

        /** Starts/stops party mode; returns the URL friends should open. */
        @JavascriptInterface
        public String setPartyEnabled(boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("partyEnabled", enabled).apply();
            if (!enabled) {
                PartyServer.stop();
                return "";
            }
            return PartyServer.start() ? PartyServer.url() : "";
        }

        @JavascriptInterface
        public void setPartyState(String title, String artist,
                                  String line, String next, boolean playing) {
            PartyServer.update(title, artist, line, next, playing);
        }

        @JavascriptInterface
        public void setShakeEnabled(final boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("shakeEnabled", enabled).apply();
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (enabled && foreground) startShake();
                    else stopShake();
                }
            });
        }

        @JavascriptInterface
        public void setDailyLyricEnabled(boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("dailyLyricEnabled", enabled).apply();
            if (enabled) DailyLyric.schedule(MainActivity.this);
            else DailyLyric.cancel(MainActivity.this);
        }

        @JavascriptInterface
        public void setWatchEnabled(boolean enabled) {
            getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("watchEnabled", enabled).apply();
            if (!enabled) {
                NotificationManager nm = (NotificationManager)
                        getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(4207);
            }
        }

        @JavascriptInterface
        public void control(final String action) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    MediaController controller = pick();
                    if (controller == null) return;
                    MediaController.TransportControls controls =
                            controller.getTransportControls();
                    if ("play".equals(action)) controls.play();
                    else if ("pause".equals(action)) controls.pause();
                    else if ("next".equals(action)) controls.skipToNext();
                    else if ("prev".equals(action)) controls.skipToPrevious();
                    else if (action.startsWith("seek:")) {
                        try {
                            final long target = Long.parseLong(action.substring(5));
                            seekAll(target);
                            // Spotify sometimes drops the first seek while
                            // buffering; send it once more shortly after.
                            handler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    MediaController c = pick();
                                    if (c != null && c.getPlaybackState() != null
                                            && Math.abs(c.getPlaybackState().getPosition()
                                                    - target) > 3000) {
                                        seekAll(target);
                                    }
                                }
                            }, 800L);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            });
        }
    }
}
