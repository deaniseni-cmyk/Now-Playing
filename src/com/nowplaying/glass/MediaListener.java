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
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            check();
            if (running) handler.postDelayed(this, 2000L);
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
            if (!prefs.getBoolean("promptEnabled", true)) {
                cancelPrompt();
                return;
            }

            MediaController playing = pickPlaying();
            if (playing == null) {
                // Forget the last prompted song after a minute of silence so
                // playing it again later asks again.
                if (lastPlayingAt > 0 && System.currentTimeMillis() - lastPlayingAt > 60000L) {
                    lastPromptedKey = "";
                }
                return;
            }
            lastPlayingAt = System.currentTimeMillis();

            MediaMetadata md = playing.getMetadata();
            String title = str(md, MediaMetadata.METADATA_KEY_TITLE);
            String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST);
            if (artist.isEmpty()) artist = str(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            String album = str(md, MediaMetadata.METADATA_KEY_ALBUM);
            String key = playing.getPackageName() + "|" + title + "|" + artist + "|" + album;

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
