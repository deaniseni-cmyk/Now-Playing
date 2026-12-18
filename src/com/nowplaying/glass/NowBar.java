package com.nowplaying.glass;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Posts the song as an Android Live Update ("promoted ongoing" notification).
 * On Samsung One UI 8+ Live Updates are routed into the Now Bar; One UI 9.5
 * moves that pill up around the selfie camera (Dynamic Island style), so this
 * same notification becomes the island pill there with no extra work.
 *
 * ProgressStyle / setShortCriticalText only exist on API 36+, and this app
 * compiles against API 33, so those pieces are applied via reflection and
 * simply skipped on older phones (they get a normal ongoing notification).
 */
final class NowBar {
    static final String CHANNEL_ID = "now_bar";
    static final String WAVES_CHANNEL_ID = "now_bar_waves";
    static final int NOTIF_ID = 4202;
    static final int WAVES_ID = 4203;

    // Cached bitmaps: regenerating (and re-parcelling) big bitmaps on every
    // re-post was a big part of the lag Dean felt. The pill re-posts about
    // once a second for the countdown, so its bitmaps must be small + reused.
    private static Bitmap cachedTracker;
    private static int cachedTrackerAccent;
    private static Bitmap cachedLargeIcon;
    private static String cachedLargeIconKey = "";

    private NowBar() {
    }

    static void post(Context ctx, String title, String artist, String album, String line,
                     long positionMs, long durationSec, boolean playing, Bitmap art,
                     List<Long> lineTimesSec, int accent, float[] levels) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        ensureChannel(ctx, nm);
        long positionSec = positionMs / 1000L;

        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                ctx, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL_ID)
                : new Notification.Builder(ctx);
        if (Build.VERSION.SDK_INT >= 23) {
            b.setSmallIcon(Icon.createWithBitmap(tracker(accent)));
        } else {
            b.setSmallIcon(R.drawable.ic_stat_nowplaying);
        }
        b.setContentTitle(title)
                .setContentText(line == null || line.isEmpty()
                        ? (album == null || album.isEmpty() ? "♪" : album)
                        : "♪  " + line)
                .setSubText(artist)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(accent);
        b.setLargeIcon(cachedLargeIcon(title, artist, album, art, accent, levels, positionMs));

        long remaining = Math.max(0L, durationSec - positionSec);
        b.setShowWhen(false);

        // Icon + label buttons: Samsung renders the label chip, so put the
        // symbol in the label too; the drawable icon shows where supported.
        b.addAction(iconAction(playing ? R.drawable.ic_pause : R.drawable.ic_play,
                playing ? "\u275A\u275A Pause" : "\u25B6 Play",
                actionPi(ctx, NowBarReceiver.ACTION_PLAY_PAUSE, 11), 0));
        b.addAction(iconAction(R.drawable.ic_next, "\u23ED Next",
                actionPi(ctx, NowBarReceiver.ACTION_NEXT, 12), 0));
        b.addAction(iconAction(R.drawable.ic_hide, "\u2715 Hide",
                actionPi(ctx, NowBarReceiver.ACTION_HIDE, 13), 4));

        // Ask Android 16+ to promote this to a Live Update. The typed constant
        // only exists from API 36.1, so use its documented string key.
        Bundle extras = new Bundle();
        extras.putBoolean("android.requestPromotedOngoing", true);
        // Xiaomi Hyper Island (HyperOS Focus Notification): same pill,
        // extra payload only Xiaomi SystemUI reads. Samsung ignores it.
        // Untested — Dean has no Xiaomi; shipped as 1.7 beta for testers.
        Bundle hyper = hyperIslandExtras(ctx, title, artist, line, remaining,
                durationSec, positionSec, accent,
                cachedLargeIcon(title, artist, album, art, accent, levels, positionMs));
        if (hyper != null) extras.putAll(hyper);
        b.addExtras(extras);

        // ProgressStyle pill for the Now Bar / lock screen. Painted hills
        // cannot live in this card (BigPicture kills promotion, 1.9;
        // Samsung strips text colours, 2.2) — they live in the floating
        // Cancel any leftover companion card from 2.0/2.1.
        nm.cancel(WAVES_ID);
        if (!applyProgressStyle(ctx, b, positionSec, durationSec, lineTimesSec, accent, levels)) {
            if (durationSec > 0) {
                b.setProgress((int) durationSec, (int) Math.min(positionSec, durationSec), false);
            }
        }
        applyShortCriticalText(b, playing ? "-" + clock(remaining) : "❚❚");

        nm.notify(NOTIF_ID, b.build());
    }

    private static boolean isXiaomi() {
        String m = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase(Locale.US);
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco");
    }

    private static Bundle hyperIslandExtras(Context ctx, String title, String artist,
                                            String line, long remaining, long durationSec,
                                            long positionSec, int accent, Bitmap cover) {
        if (!isXiaomi()) return null;
        try {
            String lyric = line == null || line.isEmpty() ? title : line;
            String pic = "miui.focus.pic_cover";
            org.json.JSONObject picInfo = new org.json.JSONObject()
                    .put("type", 1).put("pic", pic);
            org.json.JSONObject big = new org.json.JSONObject()
                    .put("imageTextInfoLeft", new org.json.JSONObject()
                            .put("type", 1)
                            .put("picInfo", picInfo)
                            .put("textInfo", new org.json.JSONObject()
                                    .put("title", lyric)
                                    .put("content", artist == null ? "" : artist)))
                    .put("imageTextInfoRight", new org.json.JSONObject()
                            .put("type", 2)
                            .put("textInfo", new org.json.JSONObject()
                                    .put("title", "-" + clock(remaining))));
            org.json.JSONObject island = new org.json.JSONObject()
                    .put("islandProperty", 1)
                    .put("islandPriority", 2)
                    .put("bigIslandArea", big)
                    .put("smallIslandArea", new org.json.JSONObject()
                            .put("picInfo", picInfo));
            int progress = durationSec > 0
                    ? (int) Math.min(100, positionSec * 100 / durationSec) : 0;
            org.json.JSONObject param = new org.json.JSONObject()
                    .put("protocol", 3)
                    .put("business", "nowplaying_lyrics")
                    .put("updatable", true)
                    .put("ticker", lyric)
                    .put("tickerPic", pic)
                    .put("aodTitle", lyric)
                    .put("aodPic", pic)
                    .put("enableFloat", true)
                    .put("isShowNotification", true)
                    .put("param_island", island)
                    .put("coverInfo", new org.json.JSONObject()
                            .put("picCover", pic)
                            .put("title", title)
                            .put("content", artist == null ? "" : artist)
                            .put("subContent", lyric))
                    .put("progressInfo", new org.json.JSONObject()
                            .put("progress", progress)
                            .put("colorProgress",
                                    String.format(Locale.US, "#%06X", accent & 0xFFFFFF)));
            org.json.JSONObject root = new org.json.JSONObject().put("param_v2", param);
            Bundle pics = new Bundle();
            if (cover != null) pics.putParcelable(pic, cover);
            Bundle out = new Bundle();
            out.putString("miui.focus.param", root.toString());
            out.putBundle("miui.focus.pics", pics);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    static void cancel(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(NOTIF_ID);
            nm.cancel(WAVES_ID);
        }
    }

    /**
     * Companion card that sits right under the pill card: the layered hills,
     * full width, at the bottom of the stack — where Dean drew them.
     *
     * This has to be a second notification: a BigPicture banner inside the
     * pill card itself breaks Now Bar promotion (confirmed on Dean's phone,
     * v1.9; only Standard/BigText/Call/Progress/Metric styles may promote).
     * The pill keeps the Now Bar + lock screen spot, this card carries the
     * waves underneath it, locked and unlocked. Posted only when the song
     * or lyric line changes, so it costs almost nothing.
     */
    static void postWaves(Context ctx, String title, String artist, String line,
                          long positionMs, int accent, float[] levels) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        ensureWavesChannel(ctx, nm);

        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                ctx, 14, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, WAVES_CHANNEL_ID)
                : new Notification.Builder(ctx);
        if (Build.VERSION.SDK_INT >= 23) {
            b.setSmallIcon(Icon.createWithBitmap(tracker(accent)));
        } else {
            b.setSmallIcon(R.drawable.ic_stat_nowplaying);
        }
        // No title/text rows: in 2.0 they pushed the banner below the
        // fold, so all Dean saw was the hills still sitting in the icon.
        // The card is just the hills, right under the pill card.
        b.setContentTitle("")
                .setContentText("")
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(accent);

        Notification.BigPictureStyle style = new Notification.BigPictureStyle()
                .bigPicture(hillsBanner(accent, levels, positionMs))
                .setBigContentTitle("")
                .setSummaryText("")
                .bigLargeIcon((Bitmap) null);
        if (Build.VERSION.SDK_INT >= 31) style.showBigPictureWhenCollapsed(true);
        b.setStyle(style);

        nm.notify(WAVES_ID, b.build());
    }

    private static void ensureWavesChannel(Context ctx, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        if (nm.getNotificationChannel(WAVES_CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                WAVES_CHANNEL_ID, "Now Bar waves",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Layered hills under the Now Bar lyric pill");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private static Bitmap tracker(int accent) {
        if (cachedTracker == null || cachedTrackerAccent != accent) {
            cachedTracker = trackerBitmap(accent);
            cachedTrackerAccent = accent;
        }
        return cachedTracker;
    }

    private static Bitmap cachedLargeIcon(String title, String artist, String album,
                                          Bitmap art, int accent, float[] levels,
                                          long positionMs) {
        // One tile per song per second: the visualizer bars on the cover
        // bounce once a second, in step with the pill re-post.
        String key = title + "|" + artist + "|" + album + "|" + accent
                + "|" + (positionMs / 1000L);
        if (cachedLargeIcon == null || !key.equals(cachedLargeIconKey)) {
            cachedLargeIcon = largeIcon(art, accent, levels, positionMs);
            cachedLargeIconKey = key;
        }
        return cachedLargeIcon;
    }

    private static Notification.Action iconAction(int icon, String title, PendingIntent pi, int semantic) {
        Notification.Action.Builder ab = new Notification.Action.Builder(icon, title, pi);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            ab.setSemanticAction(semantic);
        }
        return ab.build();
    }

    private static PendingIntent actionPi(Context ctx, String action, int requestCode) {
        Intent intent = new Intent(ctx, NowBarReceiver.class);
        intent.setAction(action);
        return PendingIntent.getBroadcast(
                ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void ensureChannel(Context ctx, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Now Bar", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Live lyric pill on the lock screen / Now Bar");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    /** Notification.ProgressStyle via reflection (API 36+). Returns success. */
    private static boolean applyProgressStyle(Context ctx, Notification.Builder b,
                                              long positionSec, long durationSec,
                                              List<Long> lineTimesSec, int accent, float[] levels) {
        if (Build.VERSION.SDK_INT < 36 || durationSec <= 0) return false;
        try {
            Class<?> styleClass = Class.forName("android.app.Notification$ProgressStyle");
            Class<?> segmentClass = Class.forName("android.app.Notification$ProgressStyle$Segment");
            Object style = styleClass.getConstructor().newInstance();

            Constructor<?> segmentCtor = segmentClass.getConstructor(int.class);
            java.lang.reflect.Method setColor =
                    segmentClass.getMethod("setColor", int.class);
            java.lang.reflect.Method addSegment =
                    styleClass.getMethod("addProgressSegment", segmentClass);
            // One segment per lyric line, alternating shades of the album
            // colour, so the bar reads like the song's structure.
            java.util.List<Long> cuts = lineTimesSec;
            if (cuts == null || cuts.size() <= 1) {
                cuts = new java.util.ArrayList<>();
                for (long t = 4; t < durationSec; t += 4) cuts.add(t);
            }
            if (cuts.size() > 1 || durationSec > 4) {
                long prev = 0L;
                int i = 0;
                for (long at : cuts) {
                    long end = Math.min(Math.max(at, prev), durationSec);
                    if (end - prev >= 1) {
                        Object seg = segmentCtor.newInstance((int) (end - prev));
                        setColor.invoke(seg, shade(accent,
                                0.4f + 0.6f * waveAt(levels, i, positionSec)));
                        addSegment.invoke(style, seg);
                        prev = end;
                        i++;
                    }
                    if (prev >= durationSec) break;
                }
                if (prev < durationSec) {
                    Object seg = segmentCtor.newInstance((int) (durationSec - prev));
                    setColor.invoke(seg, shade(accent,
                            0.4f + 0.6f * waveAt(levels, i, positionSec)));
                    addSegment.invoke(style, seg);
                }
            } else {
                Object segment = segmentCtor.newInstance((int) durationSec);
                setColor.invoke(segment, accent);
                addSegment.invoke(style, segment);
            }
            styleClass.getMethod("setProgress", int.class)
                    .invoke(style, (int) Math.min(positionSec, durationSec));
            try {
                // Styled by progress: Samsung ignored our segment colours
                // with this off (bar rendered plain white, Dean's v1.9.1
                // screenshot), so let the system colour the filled part.
                styleClass.getMethod("setStyledByProgress", boolean.class)
                        .invoke(style, Boolean.TRUE);
            } catch (Exception ignored) {
            }
            if (Build.VERSION.SDK_INT >= 23) {
                try {
                    Icon tracker = Icon.createWithBitmap(tracker(accent));
                    styleClass.getMethod("setProgressTrackerIcon", Icon.class)
                            .invoke(style, tracker);
                } catch (Exception ignored) {
                }
            }
            b.setStyle((Notification.Style) style);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Builder.setShortCriticalText via reflection (API 36+): the pill text. */
    private static void applyShortCriticalText(Notification.Builder b, String text) {
        if (Build.VERSION.SDK_INT < 36) return;
        try {
            Method m = Notification.Builder.class.getMethod("setShortCriticalText", String.class);
            m.invoke(b, text);
        } catch (Exception ignored) {
        }
    }

    private static int shade(int color, float factor) {
        return Color.rgb(
                Math.min(255, Math.round(Color.red(color) * factor)),
                Math.min(255, Math.round(Color.green(color) * factor)),
                Math.min(255, Math.round(Color.blue(color) * factor)));
    }

    /** Album-colour circle with three clean white bars — same mark as
     *  the app icon and status icon, no music-note glyph. */
    private static Bitmap trackerBitmap(int accent) {
        int size = 72;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(accent);
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);
        paint.setColor(Color.WHITE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(size * 0.11f);
        float[] heights = {0.30f, 0.52f, 0.38f};
        for (int i = 0; i < 3; i++) {
            float x = size * (0.32f + i * 0.18f);
            float half = size * heights[i] / 2f;
            canvas.drawLine(x, size / 2f - half, x, size / 2f + half, paint);
        }
        return bmp;
    }

    /** Dominant saturated colour of the album art, for tinting the pill. */
    static int extractAccent(Bitmap art) {
        int fallback = 0xFF7B2FF7;
        if (art == null) return fallback;
        try {
            Bitmap small = Bitmap.createScaledBitmap(art, 24, 24, true);
            long r = 0, g = 0, b = 0, weight = 0;
            for (int y = 0; y < 24; y++) {
                for (int x = 0; x < 24; x++) {
                    int px = small.getPixel(x, y);
                    float[] hsv = new float[3];
                    Color.colorToHSV(px, hsv);
                    if (hsv[1] < 0.35f || hsv[2] < 0.25f) continue;
                    long w = Math.round(hsv[1] * 100);
                    r += Color.red(px) * w;
                    g += Color.green(px) * w;
                    b += Color.blue(px) * w;
                    weight += w;
                }
            }
            if (weight == 0) return fallback;
            int color = Color.rgb((int) (r / weight), (int) (g / weight), (int) (b / weight));
            // Brighten dark colours so the pill still pops on a dark lock screen.
            float[] hsv = new float[3];
            Color.colorToHSV(color, hsv);
            if (hsv[2] < 0.9f) hsv[2] = 0.9f;
            if (hsv[1] < 0.8f) hsv[1] = 0.8f;
            return Color.HSVToColor(hsv);
        } catch (Exception e) {
            return fallback;
        }
    }

    /** Wave height 0..1 for segment i: real FFT levels when we have them,
     *  otherwise a musical-looking pseudo wave that moves with the song. */
    private static float waveAt(float[] levels, int i, long positionSec) {
        if (levels != null && levels.length > 0) {
            float v = levels[Math.abs(i) % levels.length];
            if (v > 0.02f) return Math.min(1f, v);
        }
        double t = positionSec * 0.9 + i * 1.7;
        return (float) (0.5 + 0.5 * Math.sin(t) * Math.sin(t * 0.37 + 1.3));
    }

    /** Rounded album cover with the app's visualizer bars across the
     *  bottom — Dean's pick: same waves as inside the app, in Samsung's
     *  real Now Bar pill, no home-made bar. */
    private static Bitmap largeIcon(Bitmap art, int accent, float[] levels,
                                    long positionMs) {
        int size = 192;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        android.graphics.RectF rect = new android.graphics.RectF(4, 4, size - 4, size - 4);
        float radius = size * 0.2f;
        canvas.save();
        android.graphics.Path clip = new android.graphics.Path();
        clip.addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW);
        canvas.clipPath(clip);

        // Dark album-colour backdrop; the cover itself fills the tile.
        paint.setShader(new android.graphics.LinearGradient(0, 0, 0, size,
                shade(accent, 0.32f), Color.rgb(8, 8, 14),
                android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, size, size, paint);
        paint.setShader(null);
        if (art != null) {
            int side = Math.min(art.getWidth(), art.getHeight());
            Bitmap square = Bitmap.createBitmap(art,
                    (art.getWidth() - side) / 2, (art.getHeight() - side) / 2, side, side);
            canvas.drawBitmap(Bitmap.createScaledBitmap(square, size, size, true), 0, 0, paint);
        } else {
            paint.setColor(Color.argb(230, 255, 255, 255));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(size * 0.055f);
            float[] heights = {0.22f, 0.38f, 0.50f, 0.34f, 0.20f};
            for (int i = 0; i < 5; i++) {
                float x = size * (0.30f + i * 0.10f);
                float half = size * heights[i] / 2f;
                canvas.drawLine(x, size * 0.42f - half,
                        x, size * 0.42f + half, paint);
            }
        }

        // Visualizer bars like in the app: white rounded bars over a dark
        // fade at the bottom of the cover, real FFT or pseudo-wave.
        paint.setShader(new android.graphics.LinearGradient(0, size * 0.55f, 0, size,
                Color.argb(0, 0, 0, 0), Color.argb(190, 0, 0, 0),
                android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0, size * 0.55f, size, size, paint);
        paint.setShader(null);
        int n = 24;
        float stripH = size * 0.34f;
        float cy = size - stripH / 2 - size * 0.04f;
        float bw = size / (float) n;
        boolean real = false;
        if (levels != null && levels.length > 0) {
            for (float v : levels) if (v > 0.02f) { real = true; break; }
        }
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(bw * 0.64f);
        paint.setColor(Color.argb(220, 255, 255, 255));
        for (int i = 0; i < n; i++) {
            double v;
            if (real) {
                v = levels[Math.min(levels.length - 1, i * levels.length / n)];
            } else {
                double e = Math.sin(i / (double) n * Math.PI) * 0.55 + 0.45;
                v = (Math.sin(positionMs / 260.0 + i * 0.55)
                        + Math.sin(positionMs / 410.0 + i * 1.3) * 0.7
                        + Math.sin(positionMs / 170.0 + i * 0.21) * 0.5 + 2.2)
                        / 4.4 * e;
            }
            float hh = Math.max(size * 0.03f, (float) v * stripH * 0.96f);
            float x = i * bw + bw / 2;
            canvas.drawLine(x, cy - hh / 2, x, cy + hh / 2, paint);
        }
        paint.setStrokeCap(Paint.Cap.BUTT);
        canvas.restore();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(7f);
        paint.setColor(accent);
        canvas.drawRoundRect(rect, radius, radius, paint);
        return bmp;
    }

    /** Wide layered-hills banner for the companion waves card. Phase comes
     *  from the song position in millis; re-posted every second so the
     *  hills visibly roll. Kept small so the re-post stays cheap. */
    private static Bitmap hillsBanner(int accent, float[] levels, long positionMs) {
        int w = 640, h = 176;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new android.graphics.LinearGradient(0, 0, 0, h,
                shade(accent, 0.30f), Color.rgb(8, 8, 14),
                android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);
        double phase = positionMs / 650.0;
        float energy = 0.55f;
        if (levels != null && levels.length > 0) {
            float sum = 0f;
            for (float v : levels) sum += v;
            if (sum / levels.length > 0.03f) {
                energy = Math.min(1f, 0.35f + sum / levels.length);
            }
        }
        int[] alphas = {80, 120, 175, 255};
        float[] baseY = {0.38f, 0.52f, 0.66f, 0.80f};
        float[] amps = {0.16f, 0.18f, 0.16f, 0.12f};
        for (int layer = 0; layer < 4; layer++) {
            int col = layer == 3 ? shade(accent, 1.2f)
                    : shade(accent, 0.5f + layer * 0.2f);
            paint.setColor(Color.argb(alphas[layer],
                    Color.red(col), Color.green(col), Color.blue(col)));
            android.graphics.Path hill = new android.graphics.Path();
            hill.moveTo(0, h);
            for (int x = 0; x <= w; x += 8) {
                double t = x / (double) w;
                double y = baseY[layer]
                        + Math.sin(t * 6.0 + phase * (0.7 + layer * 0.35) + layer * 1.7)
                                * amps[layer] * energy
                        + Math.sin(t * 13.0 - phase * 1.3 + layer)
                                * amps[layer] * 0.35 * energy;
                hill.lineTo(x, (float) (y * h));
            }
            hill.lineTo(w, h);
            hill.close();
            canvas.drawPath(hill, paint);
        }
        return bmp;
    }


    /**
     * Layered hills drawn with block characters: 3 rows x 40 columns,
     * each column's height from layered sines (plus real FFT energy when
     * present), coloured in shades of the album accent. Phase comes from
     * the song position, so re-posting twice a second makes them roll.
     */
    private static void appendHills(SpannableStringBuilder out, int accent,
                                    float[] levels, long positionMs) {
        int cols = 40;
        int rows = 3;
        float energy = 0.62f;
        if (levels != null && levels.length > 0) {
            float sum = 0f;
            for (float v : levels) sum += v;
            if (sum / levels.length > 0.03f) {
                energy = Math.min(1f, 0.4f + sum / levels.length);
            }
        }
        double phase = positionMs / 650.0;
        int[] heights = new int[cols]; // 0..rows*8
        for (int x = 0; x < cols; x++) {
            double t = x / (double) cols;
            double h = 0.52
                    + Math.sin(t * 6.0 + phase) * 0.26 * energy
                    + Math.sin(t * 11.0 - phase * 1.4 + 1.7) * 0.14 * energy
                    + Math.sin(t * 23.0 + phase * 2.1) * 0.05 * energy;
            heights[x] = (int) Math.round(
                    Math.max(0.04, Math.min(1.0, h)) * rows * 8);
        }
        String blocks = " \u2581\u2582\u2583\u2584\u2585\u2586\u2587\u2588";
        float[] shades = {0.55f, 0.85f, 1.2f};
        for (int row = 0; row < rows; row++) {
            int start = out.length();
            for (int x = 0; x < cols; x++) {
                int level = heights[x] - (rows - 1 - row) * 8;
                if (level < 0) level = 0;
                if (level > 8) level = 8;
                out.append(blocks.charAt(level));
            }
            out.setSpan(new ForegroundColorSpan(shade(accent, shades[row])),
                    start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new RelativeSizeSpan(0.82f),
                    start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (row < rows - 1) out.append("\n");
        }
    }

    private static String clock(long seconds) {
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60);
    }
}
