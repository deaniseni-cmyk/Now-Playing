package com.nowplaying.glass;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;

/**
 * Real bars via the microphone: no screen-share popup (Dean rejected that),
 * the mic permission is already granted. When music plays through the
 * phone speaker, the mic hears it and the FFT bands are the real song.
 * With headphones it hears the room instead, so this is a toggle, off by
 * default. Nothing is recorded or stored — samples are analysed for bar
 * heights and thrown away.
 */
public class MicService extends Service {
    static final String ACTION_STOP = "com.nowplaying.glass.MIC_STOP";
    private static final int NOTIF_ID = 4205;
    private static final String CHANNEL_ID = "mic_bars";
    private static final int FFT_SIZE = 1024;
    private static final int BANDS = 40;

    static volatile float[] levels;
    static volatile long levelsAt = 0L;
    static volatile boolean running = false;

    private AudioRecord record;
    private volatile boolean alive;

    static boolean fresh() {
        return running && levels != null
                && System.currentTimeMillis() - levelsAt < 800L;
    }

    static float[] freshLevels24() {
        if (!fresh()) return null;
        float[] src = levels;
        float[] out = new float[24];
        for (int i = 0; i < 24; i++) {
            out[i] = src[Math.min(src.length - 1, i * src.length / 24)];
        }
        return out;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        // 128 = FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotification(), 128);
        } else {
            startForeground(NOTIF_ID, buildNotification());
        }
        try {
            int sampleRate = 44100;
            int minBuffer = AudioRecord.getMinBufferSize(sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            record = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuffer, FFT_SIZE * 2 * 4));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                stopSelf();
                return START_NOT_STICKY;
            }
            record.startRecording();
            alive = true;
            running = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    readLoop();
                }
            }, "mic-fft").start();
        } catch (Exception e) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void readLoop() {
        short[] buffer = new short[FFT_SIZE];
        float[] samples = new float[FFT_SIZE];
        int filled = 0;
        while (alive && record != null) {
            int read;
            try {
                read = record.read(buffer, 0, buffer.length);
            } catch (Exception e) {
                break;
            }
            if (read <= 0) continue;
            for (int i = 0; i < read; i++) {
                samples[filled++] = buffer[i] / 32768f;
                if (filled == FFT_SIZE) {
                    levels = bands(samples);
                    levelsAt = System.currentTimeMillis();
                    filled = 0;
                }
            }
        }
    }

    private static float[] bands(float[] samples) {
        int n = FFT_SIZE;
        double[] re = new double[n];
        double[] im = new double[n];
        for (int i = 0; i < n; i++) {
            double window = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1));
            re[i] = samples[i] * window;
        }
        fft(re, im);
        int bins = n / 2;
        float[] out = new float[BANDS];
        for (int i = 0; i < BANDS; i++) {
            int from = (int) (Math.pow(i / (double) BANDS, 2.2) * bins * 0.42) + 1;
            int to = (int) (Math.pow((i + 1) / (double) BANDS, 2.2) * bins * 0.42) + 1;
            if (to <= from) to = from + 1;
            double max = 0.0;
            for (int k = from; k < to && k < bins; k++) {
                max = Math.max(max, Math.hypot(re[k], im[k]));
            }
            // Mic levels are quieter than capture; scale up a bit.
            out[i] = (float) Math.min(1.0, Math.sqrt(max / 6.0));
        }
        return out;
    }

    private static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            double wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cwr = 1, cwi = 0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    double vr = re[b] * cwr - im[b] * cwi;
                    double vi = re[b] * cwi + im[b] * cwr;
                    re[b] = re[a] - vr;
                    im[b] = im[a] - vi;
                    re[a] += vr;
                    im[a] += vi;
                    double nwr = cwr * wr - cwi * wi;
                    cwi = cwr * wi + cwi * wr;
                    cwr = nwr;
                }
            }
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null
                && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Microphone bars",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
        Intent stop = new Intent(this, MicService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 23, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 24, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_stat_nowplaying)
                .setContentTitle("Now Playing bars")
                .setContentText("Microphone hears the music for the bars")
                .setContentIntent(openPi)
                .addAction(0, "Stop", stopPi)
                .setOngoing(true)
                .setShowWhen(false)
                .build();
    }

    @Override
    public void onDestroy() {
        alive = false;
        running = false;
        levels = null;
        try {
            if (record != null) {
                record.stop();
                record.release();
            }
        } catch (Exception ignored) {
        }
        record = null;
        super.onDestroy();
    }
}
