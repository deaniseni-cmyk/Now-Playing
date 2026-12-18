package com.nowplaying.glass;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String artSentFor = "";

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

    // ---------- media session ----------

    boolean hasAccess() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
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

    private void push() {
        try {
            JSONObject o = new JSONObject();
            boolean access = hasAccess();
            o.put("access", access);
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
                    playing = state.getState() == PlaybackState.STATE_PLAYING;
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
                            controls.seekTo(Long.parseLong(action.substring(5)));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            });
        }
    }
}
