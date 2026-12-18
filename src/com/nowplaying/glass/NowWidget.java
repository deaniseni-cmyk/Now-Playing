package com.nowplaying.glass;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.widget.RemoteViews;

/** Home-screen widget: cover, title, artist, current lyric line. */
public class NowWidget extends AppWidgetProvider {
    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        // Show the last known song, not a blank slate: the listener only
        // pushes on lyric-line changes, so a fresh widget would otherwise
        // sit on "Nothing playing" until the next line.
        android.content.SharedPreferences prefs =
                ctx.getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE);
        String title = prefs.getString("widgetTitle", "");
        String artist = prefs.getString("widgetArtist", "");
        String line = prefs.getString("widgetLine", "");
        for (int id : ids) {
            mgr.updateAppWidget(id, build(ctx, title, artist, line, null));
        }
    }

    private static RemoteViews build(Context ctx, String title, String artist,
                                     String line, Bitmap art) {
        RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_now);
        rv.setTextViewText(R.id.wTitle, title == null || title.isEmpty() ? "Nothing playing" : title);
        rv.setTextViewText(R.id.wArtist, artist == null ? "" : artist);
        rv.setTextViewText(R.id.wLine, line == null || line.isEmpty() ? "♪" : "♪  " + line);
        if (art != null) {
            int max = Math.max(art.getWidth(), art.getHeight());
            Bitmap small = max > 192
                    ? Bitmap.createScaledBitmap(art,
                            Math.max(1, art.getWidth() * 192 / max),
                            Math.max(1, art.getHeight() * 192 / max), true)
                    : art;
            rv.setImageViewBitmap(R.id.wArt, small);
        } else {
            rv.setImageViewResource(R.id.wArt, R.drawable.ic_launcher);
        }
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        rv.setOnClickPendingIntent(R.id.wRoot, PendingIntent.getActivity(
                ctx, 21, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        return rv;
    }

    static void update(Context ctx, String title, String artist, String line, Bitmap art) {
        try {
            ctx.getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE).edit()
                    .putString("widgetTitle", title == null ? "" : title)
                    .putString("widgetArtist", artist == null ? "" : artist)
                    .putString("widgetLine", line == null ? "" : line)
                    .apply();
            AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
            int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, NowWidget.class));
            if (ids == null || ids.length == 0) return;
            RemoteViews rv = build(ctx, title, artist, line, art);
            for (int id : ids) mgr.updateAppWidget(id, rv);
        } catch (Exception ignored) {
        }
    }
}
