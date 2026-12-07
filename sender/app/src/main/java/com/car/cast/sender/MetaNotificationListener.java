package com.car.cast.sender;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.util.List;

/**
 * Reads media sessions + nav notifications and pushes META to receiver.
 * Needs Notification Listener permission (user enables in settings).
 */
public class MetaNotificationListener extends NotificationListenerService {
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            pushMusic();
            h.postDelayed(this, 1500);
        }
    };

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        h.removeCallbacks(poll);
        h.post(poll);
    }

    @Override public void onListenerDisconnected() {
        h.removeCallbacks(poll);
        super.onListenerDisconnected();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) { pushNavIfRelevant(sbn); }
    @Override public void onNotificationRemoved(StatusBarNotification sbn) { /* no-op */ }

    private void pushMusic() {
        if (Build.VERSION.SDK_INT < 21) return;
        try {
            MediaSessionManager msm = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            List<MediaController> list = msm.getActiveSessions(new ComponentName(this, MetaNotificationListener.class));
            if (list == null || list.isEmpty()) {
                MetaSender.send(new JSONObject().put("type","music").put("title","").put("artist","").put("playing",false).put("pos",0).put("dur",0).toString());
                return;
            }
            MediaController c = list.get(0);
            MediaMetadata md = c.getMetadata();
            PlaybackState ps = c.getPlaybackState();
            String title = md == null ? "" : safe(md.getString(MediaMetadata.METADATA_KEY_TITLE));
            String artist = md == null ? "" : safe(md.getString(MediaMetadata.METADATA_KEY_ARTIST));
            long dur = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            long pos = ps == null ? 0 : ps.getPosition();
            boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            JSONObject o = new JSONObject();
            o.put("type", "music");
            o.put("title", title);
            o.put("artist", artist);
            o.put("playing", playing);
            o.put("pos", pos);
            o.put("dur", dur);
            MetaSender.send(o.toString());
        } catch (Exception ignored) { }
    }

    private void pushNavIfRelevant(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        try {
            Notification n = sbn.getNotification();
            String pkg = sbn.getPackageName() == null ? "" : sbn.getPackageName().toLowerCase();
            boolean navPkg = pkg.contains("map") || pkg.contains("navi") || pkg.contains("amap") || pkg.contains("baidu")
                    || pkg.contains("tencent.map") || pkg.contains("google.android.apps.maps") || pkg.contains("autonavi");
            // also accept category navigation
            if (!navPkg && Build.VERSION.SDK_INT >= 21) {
                navPkg = Notification.CATEGORY_NAVIGATION.equals(n.category);
            }
            if (!navPkg) return;
            android.os.Bundle ex = n.extras;
            String title = ex == null ? "" : safe(ex.getCharSequence(Notification.EXTRA_TITLE));
            String text = ex == null ? "" : safe(ex.getCharSequence(Notification.EXTRA_TEXT));
            String sub = ex == null ? "" : safe(ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
            if (title.isEmpty() && text.isEmpty()) return;
            JSONObject o = new JSONObject();
            o.put("type", "nav");
            o.put("main", title.isEmpty() ? text : title);
            o.put("sub", title.isEmpty() ? sub : text);
            o.put("icon", "↑");
            o.put("dist", sub);
            o.put("eta", "");
            o.put("progress", 0);
            MetaSender.send(o.toString());
        } catch (Exception ignored) { }
    }

    private static String safe(CharSequence cs) { return cs == null ? "" : String.valueOf(cs); }
}
