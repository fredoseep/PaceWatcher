package com.fredoseep.pacewatcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class DailyTopPlayerReceiver extends BroadcastReceiver {
    private static final String TAG = "DailyTopPlayerReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.d(TAG, "onReceive: action=" + (intent != null ? intent.getAction() : "null"));
        Context appContext = context.getApplicationContext();
        DailyTopPlayerManager.scheduleNextMidnight(appContext);

        if (Intent.ACTION_BOOT_COMPLETED.equals(intent != null ? intent.getAction() : null)) {
            if (DailyTopPlayerManager.isUpdatedToday(appContext)) {
                return;
            }
        }

        PendingResult pendingResult = goAsync();
        new Thread(() -> {
            try {
                DailyTopPlayerManager.fetchAndSaveBlocking(appContext);
            } finally {
                pendingResult.finish();
            }
        }).start();
    }
}
