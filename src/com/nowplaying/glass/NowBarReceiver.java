package com.nowplaying.glass;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import java.util.List;

/** Handles the Play/Pause, Next and Hide actions on the Now Bar pill. */
public class NowBarReceiver extends BroadcastReceiver {
    static final String ACTION_PLAY_PAUSE = "com.nowplaying.glass.NOWBAR_PLAY_PAUSE";
    static final String ACTION_NEXT = "com.nowplaying.glass.NOWBAR_NEXT";
    static final String ACTION_HIDE = "com.nowplaying.glass.NOWBAR_HIDE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        try {
            if (ACTION_HIDE.equals(action)) {
                MediaController c = pick(context);
                String key = c == null ? "" : keyOf(c);
                context.getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString("nowBarHiddenKey", key)
                        .apply();
                NowBar.cancel(context);
                return;
            }
            MediaController controller = pick(context);
            if (controller == null) return;
            MediaController.TransportControls controls = controller.getTransportControls();
            if (ACTION_NEXT.equals(action)) {
                controls.skipToNext();
            } else if (ACTION_PLAY_PAUSE.equals(action)) {
                PlaybackState state = controller.getPlaybackState();
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                    controls.pause();
                } else {
                    controls.play();
                }
            }
        } catch (Exception ignored) {
        }
    }

    static String keyOf(MediaController c) {
        MediaMetadata md = c.getMetadata();
        if (md == null) return c.getPackageName();
        String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST);
        if (artist.isEmpty()) artist = str(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        return c.getPackageName() + "|" + str(md, MediaMetadata.METADATA_KEY_TITLE)
                + "|" + artist
                + "|" + str(md, MediaMetadata.METADATA_KEY_ALBUM);
    }

    private static String str(MediaMetadata md, String key) {
        String v = md.getString(key);
        return v == null ? "" : v;
    }

    /** The playing session if there is one, otherwise a paused one with a title. */
    static MediaController pick(Context context) {
        try {
            MediaSessionManager msm = (MediaSessionManager)
                    context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            List<MediaController> sessions = msm.getActiveSessions(
                    new ComponentName(context, MediaListener.class));
            MediaController paused = null;
            for (MediaController c : sessions) {
                if (context.getPackageName().equals(c.getPackageName())) continue;
                MediaMetadata md = c.getMetadata();
                PlaybackState state = c.getPlaybackState();
                if (md == null || state == null) continue;
                if (str(md, MediaMetadata.METADATA_KEY_TITLE).isEmpty()) continue;
                if (state.getState() == PlaybackState.STATE_PLAYING) return c;
                if (state.getState() == PlaybackState.STATE_PAUSED && paused == null) {
                    paused = c;
                }
            }
            return paused;
        } catch (Exception e) {
            return null;
        }
    }
}
