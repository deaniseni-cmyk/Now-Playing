package com.nowplaying.glass;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Calendar;

/**
 * Daily lyric: one quiet notification every morning (~09:00) with a line
 * from a recently played song. Lines are stashed in prefs by MediaListener
 * as songs play. AlarmManager (inexact) + BOOT_COMPLETED reschedule —
 * no WorkManager dependency.
 */
public class DailyLyric extends BroadcastReceiver {
    static final int NOTIF_ID = 4208;
    private static final int REQUEST = 31;

    static void schedule(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(
                MediaListener.PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean("dailyLyricEnabled", false)) return;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 9);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        try {
            am.set(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pending(ctx));
        } catch (Exception ignored) {
        }
    }

    static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            try {
                am.cancel(pending(ctx));
            } catch (Exception ignored) {
            }
        }
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID);
    }

    private static PendingIntent pending(Context ctx) {
        Intent intent = new Intent(ctx, DailyLyric.class);
        intent.setAction("com.nowplaying.glass.DAILY_LYRIC");
        return PendingIntent.getBroadcast(ctx, REQUEST, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        SharedPreferences prefs = ctx.getSharedPreferences(
                MediaListener.PREFS, Context.MODE_PRIVATE);
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            schedule(ctx);
            return;
        }
        // Daily alarm: post, then arm tomorrow.
        schedule(ctx);
        if (!prefs.getBoolean("dailyLyricEnabled", false)) return;
        String line = prefs.getString("dailyLine", "");
        if (line == null || line.isEmpty()) return;
        String title = prefs.getString("dailyTitle", "");
        String artist = prefs.getString("dailyArtist", "");

        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 26
                && nm.getNotificationChannel("daily_lyric") == null) {
            NotificationChannel ch = new NotificationChannel(
                    "daily_lyric", "Daily lyric",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("One lyric line from a song you love, every morning");
            ch.setSound(null, null);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(ctx, 32, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String song = artist == null || artist.isEmpty()
                ? title : title + " — " + artist;
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, "daily_lyric")
                : new Notification.Builder(ctx);
        b.setSmallIcon(R.drawable.ic_stat_nowplaying)
                .setContentTitle("♪  " + line)
                .setContentText(song)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(line + "\n" + song))
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        nm.notify(NOTIF_ID, b.build());
    }
}
