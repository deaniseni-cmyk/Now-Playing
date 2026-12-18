package com.nowplaying.glass;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.audiofx.Visualizer;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.List;

/**
 * Watches the phone's media sessions (via notification access) and, when a
 * new song starts playing while Now Playing isn't on screen, posts a prompt:
 * "Do you want to use Now Playing?"
 */
public class MediaListener extends NotificationListenerService {
    static final String CHANNEL_ID = "song_prompt";
    static final int PROMPT_ID = 4201;
    static final String PREFS = "np";
    static final String ACTION_DISMISS = "com.nowplaying.glass.DISMISS_PROMPT";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String lastPromptedKey = "";
    private long lastPlayingAt = 0L;
    private boolean running = false;
    private boolean nowBarPosted = false;
    private String lastNowBarKey = "";
    private String lastNowBarLine = null;
    private boolean lastNowBarPlaying = false;
    private long lastNowBarPostAt = 0L;
    private long lastNowBarBucket = -1L;
    private Visualizer viz;
    private volatile float[] levels = new float[24];
    private String accentKey = "";
    private int accentColor = 0xFF7B2FF7;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            check();
            if (running) handler.postDelayed(this, 500L);
        }
    };

    private final Runnable checkOnce = new Runnable() {
        @Override
        public void run() {
            check();
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    checkSoon();
                }
            };

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        createChannel();
        running = true;
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) {
                msm.addOnActiveSessionsChangedListener(
                        sessionsListener, new ComponentName(this, MediaListener.class));
            }
        } catch (Exception ignored) {
        }
        handler.removeCallbacks(poll);
        handler.post(poll);
    }

    @Override
    public void onListenerDisconnected() {
        running = false;
        handler.removeCallbacks(poll);
        handler.removeCallbacks(checkOnce);
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) msm.removeOnActiveSessionsChangedListener(sessionsListener);
        } catch (Exception ignored) {
        }
        super.onListenerDisconnected();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // A media notification appearing/changing usually means a song just
        // started or changed, so check right away instead of waiting to poll.
        if (sbn != null && !getPackageName().equals(sbn.getPackageName())) checkSoon();
    }

    private void checkSoon() {
        handler.removeCallbacks(checkOnce);
        handler.postDelayed(checkOnce, 400L);
    }

    private void check() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean nowBarEnabled = prefs.getBoolean("nowBarEnabled", true);

            MediaController controller = NowBarReceiver.pick(this);
            if (controller == null) {
                stopViz();
                cancelNowBar();
                // Forget the last prompted song after a minute of silence so
                // playing it again later asks again.
                if (lastPlayingAt > 0 && System.currentTimeMillis() - lastPlayingAt > 60000L) {
                    lastPromptedKey = "";
                }
                return;
            }

            MediaMetadata md = controller.getMetadata();
            PlaybackState state = controller.getPlaybackState();
            String title = str(md, MediaMetadata.METADATA_KEY_TITLE);
            String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST);
            if (artist.isEmpty()) artist = str(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            String album = str(md, MediaMetadata.METADATA_KEY_ALBUM);
            String key = controller.getPackageName() + "|" + title + "|" + artist + "|" + album;
            boolean playing = state != null
                    && state.getState() == PlaybackState.STATE_PLAYING;
            if (playing) lastPlayingAt = System.currentTimeMillis();

            // ----- Now Bar pill (Live Update) -----
            String hiddenKey = prefs.getString("nowBarHiddenKey", "");
            boolean hidden = key.equals(hiddenKey);
            if (nowBarEnabled && playing
                    && !MainActivity.foreground) startViz();
            else stopViz();
            // Pill posts even while the app is open, so Dean can swipe down
            // and see it; Samsung shows it in the Now Bar on home/lock.
            if (nowBarEnabled && !hidden) {
                updateNowBar(controller, md, state, key, title, artist, album,
                        playing);
            } else {
                cancelNowBar();
            }

            // ----- song-start prompt (only when the pill is off) -----
            if (nowBarEnabled) return;
            if (!prefs.getBoolean("promptEnabled", true)) {
                cancelPrompt();
                return;
            }
            if (!playing) return;

            if (MainActivity.foreground) {
                // Already using Now Playing for this song; don't ask when
                // they leave the app mid-song.
                lastPromptedKey = key;
                return;
            }
            if (key.equals(lastPromptedKey)) return;

            String dismissedKey = prefs.getString("dismissedKey", "");
            long dismissedAt = prefs.getLong("dismissedAt", 0L);
            if (key.equals(dismissedKey)
                    && System.currentTimeMillis() - dismissedAt < 15 * 60 * 1000L) {
                lastPromptedKey = key;
                return;
            }

            notifyPrompt(title, artist, key);
            lastPromptedKey = key;
        } catch (Exception ignored) {
        }
    }

    private void updateNowBar(MediaController controller, MediaMetadata md,
                              PlaybackState state, String key, String title,
                              String artist, String album, boolean playing) {
        long durationSec = md.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000L;
        long positionMs = 0L;
        if (state != null) {
            positionMs = state.getPosition();
            if (playing) {
                positionMs += (long) (state.getPlaybackSpeed()
                        * (SystemClock.elapsedRealtime()
                                - state.getLastPositionUpdateTime()));
            }
            if (positionMs < 0) positionMs = 0;
        }

        if (!Lyrics.has(key)) {
            Lyrics.fetch(key, title, artist, album, durationSec, new Lyrics.Callback() {
                @Override
                public void onLyricsReady(String readyKey) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            lastNowBarLine = null; // force a refresh with lyrics
                            check();
                        }
                    });
                }
            });
        }
        String line = Lyrics.currentLine(key, positionMs);

        long now = System.currentTimeMillis();
        long positionSec = positionMs / 1000L;
        long bucket = positionMs / 1000L; // pill countdown ticks per second
        boolean structural = !key.equals(lastNowBarKey)
                || !line.equals(lastNowBarLine)
                || playing != lastNowBarPlaying;
        // Re-post on real changes and once per countdown second. The post
        // is cheap now (small bitmaps), so Samsung shouldn't stutter.
        if (!structural && bucket == lastNowBarBucket) return;
        if (!structural && now - lastNowBarPostAt < 900L) return;

        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (!key.equals(accentKey)) {
            accentKey = key;
            accentColor = NowBar.extractAccent(art);
        }
        float[] micLevels = MicService.freshLevels24();
        NowBar.post(this, title, artist, album, line,
                positionMs, durationSec, playing, art,
                Lyrics.lineTimesSec(key), accentColor,
                micLevels != null ? micLevels : levels);
        nowBarPosted = true;
        lastNowBarPostAt = now;
        lastNowBarBucket = bucket;
        lastNowBarPlaying = playing;
    }

    /** Real audio FFT for the waveform, when Android lets a background
     *  service have it; the pill falls back to a pseudo wave otherwise. */
    private void startViz() {
        if (viz != null) return;
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            viz = new Visualizer(0);
            viz.setCaptureSize(Math.min(1024, Visualizer.getCaptureSizeRange()[1]));
            viz.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer v, byte[] waveform, int rate) {
                }

                @Override
                public void onFftDataCapture(Visualizer v, byte[] fft, int rate) {
                    int bins = fft.length / 2;
                    float[] out = new float[24];
                    for (int i = 0; i < 24; i++) {
                        int from = (int) (Math.pow(i / 24.0, 2.2) * bins * 0.42) + 1;
                        int to = (int) (Math.pow((i + 1) / 24.0, 2.2) * bins * 0.42) + 1;
                        if (to <= from) to = from + 1;
                        double max = 0.0;
                        for (int k = from; k < to && k * 2 + 1 < fft.length; k++) {
                            max = Math.max(max, Math.hypot(fft[k * 2], fft[k * 2 + 1]));
                        }
                        out[i] = (float) Math.min(1.0, Math.sqrt(max / 110.0));
                    }
                    levels = out;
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

    private void cancelNowBar() {
        if (!nowBarPosted) return;
        NowBar.cancel(this);
        nowBarPosted = false;
        lastNowBarKey = "";
        lastNowBarLine = null;
        lastNowBarBucket = -1L;
    }

    private MediaController pickPlaying() {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            List<MediaController> sessions = msm.getActiveSessions(
                    new ComponentName(this, MediaListener.class));
            for (MediaController c : sessions) {
                if (getPackageName().equals(c.getPackageName())) continue;
                MediaMetadata md = c.getMetadata();
                PlaybackState state = c.getPlaybackState();
                if (md == null || state == null) continue;
                if (state.getState() != PlaybackState.STATE_PLAYING) continue;
                String title = str(md, MediaMetadata.METADATA_KEY_TITLE);
                if (!title.isEmpty()) return c;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void notifyPrompt(String title, String artist, String key) {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        createChannel();

        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra("from_prompt", true);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent dismiss = new Intent(this, PromptReceiver.class);
        dismiss.setAction(ACTION_DISMISS);
        dismiss.putExtra("key", key);
        PendingIntent dismissPi = PendingIntent.getBroadcast(
                this, 2, dismiss,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String song = artist.isEmpty() ? title : title + " — " + artist;

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_nowplaying)
                .setContentTitle("Do you want to use Now Playing?")
                .setContentText(song)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(song + "\nTap Open to see the lyrics light up word by word."))
                .setContentIntent(openPi)
                .addAction(0, "Open", openPi)
                .addAction(0, "Not now", dismissPi)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH);
        if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(45000L);

        nm.notify(PROMPT_ID, b.build());
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Song prompt", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Asks if you want to use Now Playing when a song starts");
        channel.setSound(null, null);
        channel.enableVibration(false);
        nm.createNotificationChannel(channel);
    }

    private void cancelPrompt() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(PROMPT_ID);
    }

    private static String str(MediaMetadata md, String key) {
        String v = md.getString(key);
        return v == null ? "" : v;
    }
}
