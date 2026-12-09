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
            String big = ex == null ? "" : safe(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (title.isEmpty() && text.isEmpty() && big.isEmpty()) return;

            String main = !title.isEmpty() ? title : (!text.isEmpty() ? text : big);
            String subLine = !text.isEmpty() && !text.equals(main) ? text : (!sub.isEmpty() ? sub : big);
            if (subLine.equals(main)) subLine = !sub.isEmpty() && !sub.equals(main) ? sub : "";
            String all = (title + " " + text + " " + sub + " " + big).trim();

            String dist = extractFirst(all, "\\d+(?:\\.\\d+)?\\s*(?:公里|km|KM|米|m|M)(?![a-zA-Z])");
            String eta = extractFirst(all, "(?:预计|ETA|eta)?\\s*\\d{1,2}:\\d{2}(?::\\d{2})?|\\d+\\s*分钟|\\d+\\s*min");
            if (dist == null) dist = !sub.isEmpty() && !sub.equals(main) ? sub : "";
            if (eta == null) eta = "";

            JSONObject o = new JSONObject();
            o.put("type", "nav");
            o.put("main", main);
            o.put("sub", subLine);
            o.put("icon", guessTurnIcon(all));
            o.put("dist", dist);
            o.put("eta", eta);
            o.put("progress", 0);
            MetaSender.send(o.toString());
        } catch (Exception ignored) { }
    }

    // ponytail: keyword heuristic; ceiling = Chinese/English common nav terms only; upgrade path = app-specific notification parsing.
    private static String guessTurnIcon(String s) {
        if (s == null) return "↑";
        String t = s.toLowerCase();
        if (t.contains("掉头") || t.contains("u-turn") || t.contains("uturn")) return "↶";
        if (t.contains("左后") || t.contains("keep left")) return "↰";
        if (t.contains("右后") || t.contains("keep right")) return "↱";
        if (t.contains("左转") || t.contains("turn left")) return "←";
        if (t.contains("右转") || t.contains("turn right")) return "→";
        if (t.contains("环岛") || t.contains("roundabout")) return "⟳";
        if (t.contains("出口") || t.contains("exit")) return "↗";
        if (t.contains("到达") || t.contains("目的地") || t.contains("arrive")) return "⚑";
        if (t.contains("直行") || t.contains("straight")) return "↑";
        return "↑";
    }

    private static String extractFirst(String s, String pattern) {
        if (s == null) return null;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(s);
            if (m.find()) return m.group().trim();
        } catch (Exception ignored) { }
        return null;
    }

    private static String safe(CharSequence cs) { return cs == null ? "" : String.valueOf(cs); }
}
