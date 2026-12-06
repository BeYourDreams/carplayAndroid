package com.car.cast.receiver;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps receiver process resident. START_STICKY so system restarts it.
 * On car head units this is usually enough; the Activity is the main UI.
 */
public class KeepAliveService extends Service {
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Low-profile foreground notification reduces kill probability on newer ROMs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            Notification n = new Notification.Builder(this)
                    .setContentTitle("CarCast 接收端运行中")
                    .setContentText("等待手机投屏连接")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .build();
            startForeground(1, n);
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
