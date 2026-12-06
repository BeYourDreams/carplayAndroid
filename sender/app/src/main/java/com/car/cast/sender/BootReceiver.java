package com.car.cast.sender;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)) {
            // ponytail: no auto-capture (needs user permission); just warm discovery via Activity optional. Keep power-safe: do nothing heavy.
            // User can tap app/notification; MainActivity auto-discovers.
        }
    }
}
