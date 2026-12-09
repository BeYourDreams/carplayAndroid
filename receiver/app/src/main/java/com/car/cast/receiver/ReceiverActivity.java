package com.car.cast.receiver;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.drawable.BitmapDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Receiver UI: Home / Now Playing / Full-screen Nav.
 * Protocol: [1 byte type][4 bytes big-endian len][payload]
 * 0x01 VIDEO (sender->receiver) JPEG
 * 0x02 CTRL  (both ways) UTF-8 command
 * 0x03 META  (sender->receiver) UTF-8 JSON (music/nav state)
 */
public class ReceiverActivity extends Activity {
    public static final int PORT = 5000;
    public static final int DISCOVERY_PORT = 5001;
    private static final String BEACON_PREFIX = "CARCAST|";
    private static final byte TYPE_VIDEO = 0x01;
    private static final byte TYPE_CTRL = 0x02;
    private static final byte TYPE_META = 0x03;
    private static final String PREFS = "carcast_receiver_ui";
    private static final String KEY_MAP_BIG = "map_big";
    private static final String KEY_ORDER = "card_order"; // comma list of ids: music,quick,tbt,phone,settings
    private static final String KEY_DISPLAY_MODE = "display_mode";

    private enum Page { HOME, NOW_PLAYING, NAV }

    private ImageView frameMini;
    private ImageView frameFull;
    private View mapPlaceholder;
    private View navPlaceholder;
    private TextView sbTime;
    private TextView sbConn;
    private TextView mapSummaryText;
    private TextView homeMusicTitle;
    private TextView homeMusicArtist;
    private TextView homeMusicPlay;
    private TextView homeTbtMain;
    private TextView homeTbtSub;
    private TextView npTitle;
    private TextView npArtist;
    private TextView npPos;
    private TextView npDur;
    private TextView npPlay;
    private SeekBar npSeek;
    private TextView navTbtMain;
    private TextView navTbtSub;
    private TextView navTbtIcon;
    private TextView navCapsuleText;
    private ProgressBar navProgress;
    private TextView navModeBtn;
    private View overlayReconnect;
    private View overlayExitNav;
    private View pageHome;
    private View pageNowPlaying;
    private View pageNav;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private DatagramSocket beaconSocket;
    private volatile DataOutputStream ctrlOut;
    private volatile long lastMoveSentMs;
    private volatile boolean connected;
    private int displayMode = 0; // 0=FIT 1=FILL 2=STRETCH
    private Page currentPage = Page.HOME;
    private boolean mapBig = true;
    private boolean musicPlaying = false;
    private long musicPosMs = 0;
    private long musicDurMs = 0;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_receiver);

        bindViews();
        loadPrefs();
        applyMapSize();
        applyDisplayMode();
        wireUi();
        showPage(Page.HOME);
        startClock();

        try { startService(new Intent(this, KeepAliveService.class)); } catch (Exception ignored) { }
        Updater.check(this, "receiver");
    }

    private void bindViews() {
        frameMini = (ImageView) findViewById(R.id.frame_mini);
        frameFull = (ImageView) findViewById(R.id.frame_full);
        mapPlaceholder = findViewById(R.id.map_placeholder);
        navPlaceholder = findViewById(R.id.nav_placeholder);
        sbTime = (TextView) findViewById(R.id.sb_time);
        sbConn = (TextView) findViewById(R.id.sb_conn);
        mapSummaryText = (TextView) findViewById(R.id.map_summary_text);
        homeMusicTitle = (TextView) findViewById(R.id.home_music_title);
        homeMusicArtist = (TextView) findViewById(R.id.home_music_artist);
        homeMusicPlay = (TextView) findViewById(R.id.home_music_play);
        homeTbtMain = (TextView) findViewById(R.id.home_tbt_main);
        homeTbtSub = (TextView) findViewById(R.id.home_tbt_sub);
        npTitle = (TextView) findViewById(R.id.np_title);
        npArtist = (TextView) findViewById(R.id.np_artist);
        npPos = (TextView) findViewById(R.id.np_pos);
        npDur = (TextView) findViewById(R.id.np_dur);
        npPlay = (TextView) findViewById(R.id.np_play);
        npSeek = (SeekBar) findViewById(R.id.np_seek);
        navTbtMain = (TextView) findViewById(R.id.nav_tbt_main);
        navTbtSub = (TextView) findViewById(R.id.nav_tbt_sub);
        navTbtIcon = (TextView) findViewById(R.id.nav_tbt_icon);
        navCapsuleText = (TextView) findViewById(R.id.nav_capsule_text);
        navProgress = (ProgressBar) findViewById(R.id.nav_progress);
        navModeBtn = (TextView) findViewById(R.id.nav_mode_btn);
        overlayReconnect = findViewById(R.id.overlay_reconnect);
        overlayExitNav = findViewById(R.id.overlay_exit_nav);
        pageHome = findViewById(R.id.page_home);
        pageNowPlaying = findViewById(R.id.page_now_playing);
        pageNav = findViewById(R.id.page_nav);
    }

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        mapBig = sp.getBoolean(KEY_MAP_BIG, true);
        displayMode = sp.getInt(KEY_DISPLAY_MODE, 0);
        applyCardOrder(sp.getString(KEY_ORDER, "music,quick,tbt,phone,settings"));
    }

    private void savePrefs() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_MAP_BIG, mapBig).putInt(KEY_DISPLAY_MODE, displayMode).putString(KEY_ORDER, currentOrderString()).apply();
    }

    private void applyCardOrder(String order) {
        if (order == null || order.trim().isEmpty()) return;
        LinearLayout col2 = (LinearLayout) findViewById(R.id.home_col2);
        LinearLayout col3 = (LinearLayout) findViewById(R.id.home_col3);
        List<String> ids = new ArrayList<String>(Arrays.asList(order.split(",")));
        for (String k : new String[]{"music","quick","tbt","phone","settings"}) { if (!ids.contains(k)) ids.add(k); }
        java.util.Map<String, View> map = new java.util.HashMap<String, View>();
        map.put("music", findViewById(R.id.card_music));
        map.put("quick", findViewById(R.id.card_quick));
        map.put("tbt", findViewById(R.id.card_tbt));
        map.put("phone", findViewById(R.id.card_phone));
        map.put("settings", findViewById(R.id.card_settings));
        col2.removeAllViews();
        col3.removeAllViews();
        int slot = 0;
        for (String id : ids) {
            View v = map.get(id); if (v == null) continue;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            lp.bottomMargin = dp(16);
            if (slot < 2) { if (slot == 1) lp.bottomMargin = 0; col2.addView(v, lp); }
            else { if (slot == ids.size() - 1) lp.bottomMargin = 0; col3.addView(v, lp); }
            slot++;
        }
        View phone = findViewById(R.id.card_phone);
        if (phone != null) phone.setVisibility(View.GONE); // no data source yet
    }

    private String currentOrderString() {
        StringBuilder sb = new StringBuilder();
        appendOrder(sb, (LinearLayout) findViewById(R.id.home_col2));
        appendOrder(sb, (LinearLayout) findViewById(R.id.home_col3));
        if (sb.indexOf("phone") < 0) { if (sb.length() > 0) sb.append(','); sb.append("phone"); }
        return sb.toString();
    }
    private void appendOrder(StringBuilder sb, LinearLayout col) {
        for (int i = 0; i < col.getChildCount(); i++) {
            String name = nameForCard(col.getChildAt(i).getId());
            if (name == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(name);
        }
    }
    private String nameForCard(int id) {
        if (id == R.id.card_music) return "music";
        if (id == R.id.card_quick) return "quick";
        if (id == R.id.card_tbt) return "tbt";
        if (id == R.id.card_phone) return "phone";
        if (id == R.id.card_settings) return "settings";
        return null;
    }

    private void wireUi() {
        findViewById(R.id.dock_home).setOnClickListener(v -> showPage(Page.HOME));
        findViewById(R.id.dock_nav).setOnClickListener(v -> openNav());
        findViewById(R.id.dock_music).setOnClickListener(v -> openNowPlaying());
        findViewById(R.id.dock_phone).setOnClickListener(v -> showReconnectIfNeeded());
        findViewById(R.id.dock_settings).setOnClickListener(v -> toggleDisplayMode());

        findViewById(R.id.card_map).setOnClickListener(v -> openNav());
        findViewById(R.id.card_tbt).setOnClickListener(v -> openNav());
        findViewById(R.id.card_music).setOnClickListener(v -> openNowPlaying());
        findViewById(R.id.card_quick).setOnClickListener(v -> { /* placeholder */ });
        findViewById(R.id.card_settings).setOnClickListener(v -> toggleDisplayMode());
        findViewById(R.id.card_phone).setOnClickListener(v -> showReconnectIfNeeded());
        findViewById(R.id.map_resize_btn).setOnClickListener(v -> { mapBig = !mapBig; applyMapSize(); savePrefs(); });
        homeMusicPlay.setOnClickListener(v -> { if (!connected) { showReconnect(); return; } sendCtrl("KEY|MEDIA_PLAY_PAUSE|DOWN"); sendCtrl("KEY|MEDIA_PLAY_PAUSE|UP"); });

        findViewById(R.id.np_prev).setOnClickListener(v -> { sendCtrl("KEY|MEDIA_PREV|DOWN"); sendCtrl("KEY|MEDIA_PREV|UP"); });
        findViewById(R.id.np_next).setOnClickListener(v -> { sendCtrl("KEY|MEDIA_NEXT|DOWN"); sendCtrl("KEY|MEDIA_NEXT|UP"); });
        npPlay.setOnClickListener(v -> { sendCtrl("KEY|MEDIA_PLAY_PAUSE|DOWN"); sendCtrl("KEY|MEDIA_PLAY_PAUSE|UP"); });
        npSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            boolean fromUser;
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean u) { fromUser = u; }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (!fromUser || musicDurMs <= 0) return;
                long pos = (long) (seekBar.getProgress() / 1000f * musicDurMs);
                sendCtrl("SEEK|" + pos);
            }
        });
        // ponytail: knob rotate on seekbar = ±5s; ceiling = local seek command only (sender may ignore), upgrade path = sender-side MediaSession seek.
        npSeek.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || musicDurMs <= 0) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                long pos = Math.min(musicDurMs, musicPosMs + 5000);
                sendCtrl("SEEK|" + pos);
                npSeek.setProgress((int) (pos * 1000 / musicDurMs));
                npPos.setText(fmtTime(pos));
                musicPosMs = pos;
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                long pos = Math.max(0, musicPosMs - 5000);
                sendCtrl("SEEK|" + pos);
                npSeek.setProgress((int) (pos * 1000 / musicDurMs));
                npPos.setText(fmtTime(pos));
                musicPosMs = pos;
                return true;
            }
            return false;
        });

        findViewById(R.id.nav_back).setOnClickListener(v -> showExitNav());
        findViewById(R.id.nav_mode_btn).setOnClickListener(v -> toggleDisplayMode());
        findViewById(R.id.nav_zoom_in).setOnClickListener(v -> sendCtrl("NAV|ZOOM_IN"));
        findViewById(R.id.nav_zoom_out).setOnClickListener(v -> sendCtrl("NAV|ZOOM_OUT"));
        findViewById(R.id.nav_overview).setOnClickListener(v -> sendCtrl("NAV|OVERVIEW"));
        findViewById(R.id.nav_capsule).setOnClickListener(v -> sendCtrl("NAV|OVERVIEW"));

        findViewById(R.id.overlay_reconnect_cancel).setOnClickListener(v -> hideOverlay(overlayReconnect));
        findViewById(R.id.overlay_reconnect_ok).setOnClickListener(v -> { hideOverlay(overlayReconnect); restartNetwork(); });
        findViewById(R.id.overlay_exit_cancel).setOnClickListener(v -> hideOverlay(overlayExitNav));
        findViewById(R.id.overlay_exit_ok).setOnClickListener(v -> { hideOverlay(overlayExitNav); showPage(Page.HOME); });

        frameFull.setOnTouchListener((v, ev) -> { sendTouch(ev, frameFull); return true; });
        // frameMini: preview only; tap handled by card click -> openNav

        installEditMode();
    }

    // ---- edit mode (no-drag swap) ----
    private boolean editMode = false;
    private View swapFirst = null;

    private void installEditMode() {
        int[] ids = new int[]{R.id.card_music, R.id.card_quick, R.id.card_tbt, R.id.card_settings};
        View.OnLongClickListener ll = v -> { toggleEditMode(); return true; };
        for (int id : ids) {
            View v = findViewById(id);
            v.setOnLongClickListener(ll);
        }
        // map card long press toggles size only (undeletable, no reorder)
        findViewById(R.id.card_map).setOnLongClickListener(v -> { mapBig = !mapBig; applyMapSize(); savePrefs(); return true; });
    }

    private void toggleEditMode() {
        editMode = !editMode;
        swapFirst = null;
        int alpha = editMode ? 0x88FFFFFF : 0xFFFFFFFF;
        // dim dock in edit mode per spec
        findViewById(R.id.dock).setAlpha(editMode ? 0.4f : 1f);
        findViewById(R.id.dock).setEnabled(!editMode);
        showToast(editMode ? getString(R.string.edit_mode) : getString(R.string.done));
        if (!editMode) savePrefs();
        // in edit mode, card clicks swap instead of navigate
        int[] ids = new int[]{R.id.card_music, R.id.card_quick, R.id.card_tbt, R.id.card_settings};
        for (int id : ids) {
            final View v = findViewById(id);
            v.setOnClickListener(editMode ? vv -> onEditTap(vv) : defaultClickFor(id));
        }
    }

    private View.OnClickListener defaultClickFor(int id) {
        if (id == R.id.card_music) return v -> openNowPlaying();
        if (id == R.id.card_tbt) return v -> openNav();
        if (id == R.id.card_settings) return v -> toggleDisplayMode();
        if (id == R.id.card_quick) return v -> { };
        return v -> { };
    }

    private void onEditTap(View v) {
        if (swapFirst == null) { swapFirst = v; v.setAlpha(0.6f); return; }
        if (swapFirst == v) { v.setAlpha(1f); swapFirst = null; return; }
        swapViews(swapFirst, v);
        swapFirst.setAlpha(1f);
        swapFirst = null;
        savePrefs();
    }

    private void swapViews(View a, View b) {
        ViewGroup pa = (ViewGroup) a.getParent();
        ViewGroup pb = (ViewGroup) b.getParent();
        if (pa == null || pb == null) return;
        int ia = pa.indexOfChild(a);
        int ib = pb.indexOfChild(b);
        ViewGroup.LayoutParams lpa = a.getLayoutParams();
        ViewGroup.LayoutParams lpb = b.getLayoutParams();
        pa.removeView(a);
        pb.removeView(b);
        if (pa == pb) {
            if (ia < ib) { pb.addView(b, ia, lpa); pa.addView(a, ib, lpb); }
            else { pa.addView(a, ib, lpb); pb.addView(b, ia, lpa); }
        } else {
            pb.addView(a, ib, lpb);
            pa.addView(b, ia, lpa);
        }
    }

    private void applyMapSize() {
        View map = findViewById(R.id.card_map);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) map.getLayoutParams();
        lp.weight = mapBig ? 2f : 1f;
        map.setLayoutParams(lp);
    }

    private void applyDisplayMode() {
        ImageView.ScaleType st;
        String label;
        if (displayMode == 0) { st = ImageView.ScaleType.FIT_CENTER; label = "适配:FIT"; }
        else if (displayMode == 1) { st = ImageView.ScaleType.CENTER_CROP; label = "适配:FILL"; }
        else { st = ImageView.ScaleType.FIT_XY; label = "适配:拉伸"; }
        frameFull.setScaleType(st);
        frameMini.setScaleType(ImageView.ScaleType.CENTER_CROP); // mini always crops
        navModeBtn.setText(label);
    }

    private void toggleDisplayMode() {
        displayMode = (displayMode + 1) % 3;
        applyDisplayMode();
        savePrefs();
        showToast(navModeBtn.getText().toString());
    }

    private void showPage(Page p) {
        if (editMode) toggleEditMode();
        currentPage = p;
        pageHome.setVisibility(p == Page.HOME ? View.VISIBLE : View.GONE);
        pageNowPlaying.setVisibility(p == Page.NOW_PLAYING ? View.VISIBLE : View.GONE);
        pageNav.setVisibility(p == Page.NAV ? View.VISIBLE : View.GONE);
        findViewById(R.id.dock_home).setSelected(p == Page.HOME);
        findViewById(R.id.dock_nav).setSelected(p == Page.NAV);
        findViewById(R.id.dock_music).setSelected(p == Page.NOW_PLAYING);
        // focus default
        if (p == Page.HOME) findViewById(R.id.card_map).requestFocus();
        else if (p == Page.NOW_PLAYING) npPlay.requestFocus();
        else if (p == Page.NAV) findViewById(R.id.nav_back).requestFocus();
    }

    private void openNav() { sendCtrl("NAV|LAUNCH"); showPage(Page.NAV); }
    private void openNowPlaying() { showPage(Page.NOW_PLAYING); }

    private void showReconnectIfNeeded() { if (!connected) showReconnect(); }
    private void showReconnect() { overlayReconnect.setVisibility(View.VISIBLE); findViewById(R.id.overlay_reconnect_ok).requestFocus(); }
    private void showExitNav() { overlayExitNav.setVisibility(View.VISIBLE); findViewById(R.id.overlay_exit_cancel).requestFocus(); }
    private void hideOverlay(View v) { v.setVisibility(View.GONE); }

    private void showToast(final String msg) {
        runOnUiThread(() -> android.widget.Toast.makeText(ReceiverActivity.this, msg, android.widget.Toast.LENGTH_SHORT).show());
    }

    private void startClock() {
        final Runnable tick = new Runnable() {
            @Override public void run() {
                sbTime.setText(timeFmt.format(new Date()));
                ui.postDelayed(this, 10000);
            }
        };
        tick.run();
    }

    private int dp(int v) { return Math.round(getResources().getDisplayMetrics().density * v); }

    // ---- networking ----
    @Override
    protected void onResume() {
        super.onResume();
        if (!running) {
            running = true;
            new Thread(this::acceptLoop, "receiver-accept").start();
            new Thread(this::beaconLoop, "receiver-beacon").start();
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        closeServer();
        closeBeacon();
        super.onDestroy();
    }

    private void restartNetwork() {
        closeServer();
        // acceptLoop will retry
    }

    private void acceptLoop() {
        while (running) {
            try {
                serverSocket = new ServerSocket(PORT);
                serverSocket.setReuseAddress(true);
                serverSocket.setReceiveBufferSize(256 * 1024);
                while (running) {
                    setConnected(false, "等待手机连接…");
                    Socket client = serverSocket.accept();
                    setConnected(true, "已连接: " + client.getInetAddress().getHostAddress());
                    handleClient(client);
                }
            } catch (IOException e) {
                if (running) setConnected(false, "监听中断，正在重试…");
            } finally {
                closeServer();
            }
            if (running) { try { Thread.sleep(1500); } catch (InterruptedException ignored) { return; } }
        }
    }

    private void handleClient(Socket client) {
        DataInputStream in = null;
        DataOutputStream out = null;
        byte[] buf = new byte[128 * 1024];
        try {
            client.setTcpNoDelay(true);
            client.setReceiveBufferSize(256 * 1024);
            client.setSendBufferSize(16 * 1024);
            in = new DataInputStream(client.getInputStream());
            out = new DataOutputStream(client.getOutputStream());
            ctrlOut = out;
            while (running) {
                byte type = in.readByte();
                int len = in.readInt();
                if (len <= 0 || len > 8 * 1024 * 1024) throw new IOException("bad frame size: " + len);
                if (type == TYPE_VIDEO) {
                    if (buf.length < len) buf = new byte[len];
                    in.readFully(buf, 0, len);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    final Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, opts);
                    if (bmp == null) continue;
                    runOnUiThread(() -> {
                        mapPlaceholder.setVisibility(View.GONE);
                        navPlaceholder.setVisibility(View.GONE);
                        ImageView mini = frameMini;
                        ImageView full = frameFull;
                        Bitmap old = (mini.getDrawable() instanceof BitmapDrawable) ? ((BitmapDrawable) mini.getDrawable()).getBitmap() : null;
                        mini.setImageBitmap(bmp);
                        full.setImageBitmap(bmp);
                        if (old != null && old != bmp) old.recycle();
                    });
                } else if (type == TYPE_META) {
                    if (buf.length < len) buf = new byte[len];
                    in.readFully(buf, 0, len);
                    final String json = new String(buf, 0, len, "UTF-8");
                    handleMeta(json);
                } else {
                    skipFully(in, len);
                }
            }
        } catch (IOException ignored) {
        } finally {
            ctrlOut = null;
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            try { if (out != null) out.close(); } catch (IOException ignored) { }
            try { client.close(); } catch (IOException ignored) { }
            setConnected(false, "连接已断开");
        }
    }

    private void handleMeta(final String json) {
        try {
            final JSONObject o = new JSONObject(json);
            final String type = o.optString("type", "");
            runOnUiThread(() -> applyMeta(type, o));
        } catch (Exception ignored) { }
    }

    private void applyMeta(String type, JSONObject o) {
        if ("music".equals(type)) {
            String title = o.optString("title", "");
            String artist = o.optString("artist", "");
            musicPlaying = o.optBoolean("playing", false);
            musicPosMs = o.optLong("pos", 0);
            musicDurMs = o.optLong("dur", 0);
            if (title.isEmpty()) title = getString(R.string.no_music);
            npTitle.setText(title);
            npArtist.setText(artist);
            homeMusicTitle.setText(title);
            homeMusicArtist.setText(artist);
            npPlay.setText(musicPlaying ? "⏸" : "▶");
            homeMusicPlay.setText(musicPlaying ? "⏸" : "▶");
            npPos.setText(fmtTime(musicPosMs));
            npDur.setText(fmtTime(musicDurMs));
            if (musicDurMs > 0) npSeek.setProgress((int) (musicPosMs * 1000 / musicDurMs));
            else npSeek.setProgress(0);
        } else if ("nav".equals(type)) {
            String main = o.optString("main", "");
            String sub = o.optString("sub", "");
            String icon = o.optString("icon", "↑");
            String eta = o.optString("eta", "");
            String dist = o.optString("dist", "");
            int progress = o.optInt("progress", 0);
            if (main.isEmpty()) main = getString(R.string.no_nav);
            navTbtMain.setText(main);
            navTbtSub.setText(sub.isEmpty() ? (dist + (eta.isEmpty() ? "" : " · " + eta)) : sub);
            navTbtIcon.setText(icon.isEmpty() ? "↑" : icon);
            navProgress.setProgress(Math.max(0, Math.min(1000, progress)));
            navCapsuleText.setText((dist.isEmpty() ? "剩余 --" : "剩余 " + dist) + " · " + (eta.isEmpty() ? "ETA --" : eta));
            homeTbtMain.setText(main);
            homeTbtSub.setText(sub.isEmpty() ? dist : sub);
            mapSummaryText.setText(main);
        }
    }

    private static String fmtTime(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long m = s / 60;
        long sec = s % 60;
        if (m >= 60) return String.format(Locale.US, "%d:%02d:%02d", m / 60, m % 60, sec);
        return String.format(Locale.US, "%02d:%02d", m, sec);
    }

    private static void skipFully(DataInputStream in, int len) throws IOException {
        int left = len;
        while (left > 0) {
            int n = (int) in.skip(left);
            if (n <= 0) { in.readByte(); n = 1; }
            left -= n;
        }
    }

    private void sendTouch(MotionEvent ev, ImageView view) {
        if (ctrlOut == null) return;
        int action = ev.getActionMasked();
        String name;
        if (action == MotionEvent.ACTION_DOWN) name = "DOWN";
        else if (action == MotionEvent.ACTION_MOVE) name = "MOVE";
        else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) name = "UP";
        else return;
        // ponytail: coalesce MOVE to ~60Hz to avoid flooding the control channel; DOWN/UP always sent.
        long now = android.os.SystemClock.uptimeMillis();
        if ("MOVE".equals(name)) {
            if (now - lastMoveSentMs < 16) return;
            lastMoveSentMs = now;
        } else {
            lastMoveSentMs = 0;
        }
        int[] pt = mapToImage(ev.getX(), ev.getY(), view);
        if (pt == null) return;
        sendCtrl("TOUCH|" + name + "|" + pt[0] + "|" + pt[1]);
    }

    private int[] mapToImage(float x, float y, ImageView view) {
        if (!(view.getDrawable() instanceof BitmapDrawable)) return null;
        Bitmap bmp = ((BitmapDrawable) view.getDrawable()).getBitmap();
        if (bmp == null) return null;
        Matrix m = view.getImageMatrix();
        float[] vals = new float[9];
        m.getValues(vals);
        float scale = vals[Matrix.MSCALE_X];
        float dx = vals[Matrix.MTRANS_X];
        float dy = vals[Matrix.MTRANS_Y];
        float imgW = bmp.getWidth() * scale;
        float imgH = bmp.getHeight() * scale;
        if (imgW <= 0 || imgH <= 0) return null;
        int nx = (int) ((x - dx) / imgW * 10000);
        int ny = (int) ((y - dy) / imgH * 10000);
        nx = Math.max(0, Math.min(10000, nx));
        ny = Math.max(0, Math.min(10000, ny));
        return new int[] { nx, ny };
    }

    private void sendCtrl(final String cmd) {
        final DataOutputStream out = ctrlOut;
        if (out == null) return;
        new Thread(() -> {
            try {
                byte[] payload = cmd.getBytes("UTF-8");
                synchronized (out) {
                    out.writeByte(TYPE_CTRL);
                    out.writeInt(payload.length);
                    out.write(payload);
                    out.flush();
                }
            } catch (Exception ignored) {
                ctrlOut = null;
            }
        }, "ctrl-send").start();
    }

    private void beaconLoop() {
        try {
            beaconSocket = new DatagramSocket();
            beaconSocket.setBroadcast(true);
            while (running) {
                String ip = getLocalIp();
                String name = Build.MODEL == null ? "CarReceiver" : Build.MODEL;
                String msg = BEACON_PREFIX + name + "|" + ip + "|" + PORT;
                byte[] data = msg.getBytes("UTF-8");
                sendBeacon(data, "255.255.255.255");
                try {
                    for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                        if (!nif.isUp() || nif.isLoopback()) continue;
                        for (java.net.InterfaceAddress ia : nif.getInterfaceAddresses()) {
                            InetAddress bcast = ia.getBroadcast();
                            if (bcast != null) sendBeacon(data, bcast.getHostAddress());
                        }
                    }
                } catch (Exception ignored) { }
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        } catch (Exception ignored) {
        }
    }

    private void sendBeacon(byte[] data, String addr) {
        try {
            DatagramPacket p = new DatagramPacket(data, data.length, InetAddress.getByName(addr), DISCOVERY_PORT);
            DatagramSocket s = beaconSocket;
            if (s != null) s.send(p);
        } catch (Exception ignored) { }
    }

    private void setConnected(final boolean on, final String msg) {
        connected = on;
        runOnUiThread(() -> {
            sbConn.setText(on ? "● " + getString(R.string.connected) : "● " + getString(R.string.not_connected));
            sbConn.setTextColor(on ? 0xFF5CD67A : 0xFFFF6B5E);
            if (on) {
                overlayReconnect.setVisibility(View.GONE);
            } else {
                mapPlaceholder.setVisibility(frameMini.getDrawable() == null ? View.VISIBLE : View.GONE);
                navPlaceholder.setVisibility(frameFull.getDrawable() == null ? View.VISIBLE : View.GONE);
            }
            ((TextView) findViewById(R.id.home_quick_sub)).setText(msg);
        });
    }

    private void closeServer() {
        ServerSocket s = serverSocket;
        serverSocket = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void closeBeacon() {
        DatagramSocket s = beaconSocket;
        beaconSocket = null;
        if (s != null) s.close();
    }

    private String getLocalIp() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                int ip = wm.getConnectionInfo().getIpAddress();
                if (ip != 0) return Formatter.formatIpAddress(ip);
            }
        } catch (Exception ignored) { }
        return "0.0.0.0";
    }

    @Override
    public void onBackPressed() {
        if (overlayExitNav.getVisibility() == View.VISIBLE) { hideOverlay(overlayExitNav); return; }
        if (overlayReconnect.getVisibility() == View.VISIBLE) { hideOverlay(overlayReconnect); return; }
        if (editMode) { toggleEditMode(); return; }
        if (currentPage == Page.NAV) { showExitNav(); return; }
        if (currentPage == Page.NOW_PLAYING) { showPage(Page.HOME); return; }
        // Home: forward back to phone if connected (keeps old behavior useful during mirroring)
        if (ctrlOut != null) { sendCtrl("KEY|BACK|DOWN"); sendCtrl("KEY|BACK|UP"); }
        else super.onBackPressed();
    }
}
