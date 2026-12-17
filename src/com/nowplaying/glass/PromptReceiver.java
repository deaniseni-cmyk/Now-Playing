package com.nowplaying.glass;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Handles the "Not now" action on the song prompt notification. */
public class PromptReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !MediaListener.ACTION_DISMISS.equals(intent.getAction())) return;
        String key = intent.getStringExtra("key");
        context.getSharedPreferences(MediaListener.PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString("dismissedKey", key == null ? "" : key)
                .putLong("dismissedAt", System.currentTimeMillis())
                .apply();
        NotificationManager nm =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(MediaListener.PROMPT_ID);
    }
}
