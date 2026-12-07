package com.car.cast.sender;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1001;
    private static final int DISCOVERY_PORT = 5001;
    private static final String BEACON_PREFIX = "CARCAST|";
    private static final String PREFS = "carcast_sender";
    private static final String KEY_LAST_ADDR = "last_addr";

    private EditText ipInput;
    private TextView status;
    private TextView discoverStatus;
    private TextView connBadge;
    private final ArrayList<String> deviceItems = new ArrayList<String>();
    private final LinkedHashMap<String, String> deviceAddrs = new LinkedHashMap<String, String>(); // label -> ip:port
    private ArrayAdapter<String> adapter;
    private volatile boolean discovering;
    private DatagramSocket discoverySocket;
    private boolean mirroring;
    private boolean autoRequested;

    private int selectedQuality = 55;
    private int selectedMaxSize = 720;
    private int pendingQuality = 55;
    private int pendingMaxSize = 720;
    private String pendingHost = "";
    private int pendingPort = 5000;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ipInput = (EditText) findViewById(R.id.ip_input);
        status = (TextView) findViewById(R.id.status);
        discoverStatus = (TextView) findViewById(R.id.discover_status);
        connBadge = (TextView) findViewById(R.id.conn_badge);
        ListView list = (ListView) findViewById(R.id.device_list);
        Button startBtn = (Button) findViewById(R.id.start_btn);
        Button stopBtn = (Button) findViewById(R.id.stop_btn);
        Button desktopBtn = (Button) findViewById(R.id.desktop_btn);

        String last = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAST_ADDR, "");
        if (last != null && !last.isEmpty()) ipInput.setText(last);

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, deviceItems) {
            @Override public android.view.View getView(int position, android.view.View convertView, android.view.ViewGroup parent) {
                android.view.View v = super.getView(position, convertView, parent);
                ((TextView) v).setTextColor(0xFFE6EAF0);
                return v;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            String label = deviceItems.get(pos);
            String addr = deviceAddrs.get(label);
            if (addr != null) {
                ipInput.setText(addr);
                status.setText("已选择: " + label);
            }
        });

        // ponytail: default to desktop casting (no MediaProjection permission dialog); mirror remains available.
        startBtn.setOnClickListener(v -> startDesktop());
        if (desktopBtn != null) desktopBtn.setOnClickListener(v -> { stopService(new Intent(this, DesktopService.class)); requestCapture(); });
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CaptureService.class));
            stopService(new Intent(this, DesktopService.class));
            setMirroring(false, "已断开");
        });

        Button updateBtn = (Button) findViewById(R.id.update_btn);
        updateBtn.setOnClickListener(v -> { Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show(); Updater.check(this, "sender", false); });
        Button permBtn = (Button) findViewById(R.id.perm_btn);
        permBtn.setOnClickListener(v -> checkPermissions(true));
        bindPresetButtons();

        bindAppLaunchers();
        startKeepAlive();
        // ponytail: Android 13+ needs runtime POST_NOTIFICATIONS; prompt only when missing.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 200);
        }
        Updater.check(this, "sender");
        checkPermissions(false);
    }

    private void startKeepAlive() {
        try {
            Intent svc = new Intent(this, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
            else startService(svc);
        } catch (Exception ignored) { }
    }

    private void bindAppLaunchers() {
        bindLaunch(R.id.app_nav, () -> openIntent(navIntent()));
        bindLaunch(R.id.app_music, () -> openIntent(musicIntent()));
        bindLaunch(R.id.app_phone, () -> openIntent(new Intent(Intent.ACTION_DIAL)));
        bindLaunch(R.id.app_msg, () -> openPackageOrChooser(
                new String[] {"com.tencent.mm", "com.tencent.mobileqq", "com.android.mms"},
                "选择消息应用"));
        bindLaunch(R.id.app_browser, () -> openIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.baidu.com"))));
        bindLaunch(R.id.app_video, () -> openPackageOrChooser(
                new String[] {"com.qiyi.video", "com.tencent.qqlive", "com.youku.phone", "tv.danmaku.bili", "com.ss.android.ugc.aweme"},
                "选择视频应用"));
        bindLaunch(R.id.app_home, () -> {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            openIntent(i);
        });
        bindLaunch(R.id.app_all, this::showAllApps);
    }

    private void bindLaunch(int id, Runnable action) {
        View v = findViewById(id);
        if (v != null) v.setOnClickListener(x -> action.run());
    }

    private Intent navIntent() {
        // ponytail: implicit geo intent lets user pick installed map; ceiling = no specific map forced; upgrade path = remember last choice.
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    private Intent musicIntent() {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_APP_MUSIC);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    private void openIntent(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "未找到可用应用", Toast.LENGTH_SHORT).show();
        }
    }

    private void openPackageOrChooser(String[] pkgs, String title) {
        for (String pkg : pkgs) {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { startActivity(i); return; } catch (Exception ignored) { }
            }
        }
        // Fallback: show all apps so user can pick.
        showAllApps();
    }

    private void showAllApps() {
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(Intent.CATEGORY_LAUNCHER);
            final List<ResolveInfo> infos = getPackageManager().queryIntentActivities(q, 0);
            if (infos == null || infos.isEmpty()) {
                Toast.makeText(this, "未获取到应用列表", Toast.LENGTH_SHORT).show();
                return;
            }
            Collections.sort(infos, (a, b) -> {
                String la = String.valueOf(a.loadLabel(getPackageManager()));
                String lb = String.valueOf(b.loadLabel(getPackageManager()));
                return la.compareToIgnoreCase(lb);
            });
            final ArrayList<String> labels = new ArrayList<String>();
            for (ResolveInfo ri : infos) labels.add(String.valueOf(ri.loadLabel(getPackageManager())));
            new AlertDialog.Builder(this)
                    .setTitle("选择要投屏的应用")
                    .setItems(labels.toArray(new String[0]), (d, which) -> {
                        ResolveInfo ri = infos.get(which);
                        Intent launch = new Intent(Intent.ACTION_MAIN);
                        launch.addCategory(Intent.CATEGORY_LAUNCHER);
                        launch.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { startActivity(launch); }
                        catch (Exception e) { Toast.makeText(this, "启动失败", Toast.LENGTH_SHORT).show(); }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Exception e) {
            Toast.makeText(this, "无法打开应用列表: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void setMirroring(boolean on, String msg) {
        mirroring = on;
        connBadge.setText(on ? "● 投屏中" : "● 未连接");
        connBadge.setTextColor(on ? 0xFF7CF5A5 : 0xFF9AA7B4);
        status.setText(msg);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startDiscovery();
    }

    @Override
    protected void onPause() {
        stopDiscovery();
        super.onPause();
    }

    private void startDiscovery() {
        if (discovering) return;
        discovering = true;
        discoverStatus.setText("正在搜索车机… (WiFi/USB有线)");
        new Thread(() -> {
            try {
                discoverySocket = new DatagramSocket(DISCOVERY_PORT);
                discoverySocket.setBroadcast(true);
                discoverySocket.setSoTimeout(3000);
                byte[] buf = new byte[512];
                while (discovering) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        discoverySocket.receive(p);
                        String msg = new String(p.getData(), 0, p.getLength(), "UTF-8").trim();
                        if (!msg.startsWith(BEACON_PREFIX)) continue;
                        // CARCAST|name|ip|port
                        String[] parts = msg.split("\\|");
                        if (parts.length < 4) continue;
                        String name = parts[1];
                        String ip = parts[2];
                        String port = parts[3];
                        final String addr = ip + ":" + port;
                        final String label = name + "  (" + addr + ")";
                        runOnUiThread(() -> upsertDevice(label, addr));
                    } catch (java.net.SocketTimeoutException ignored) {
                        // loop again; keeps thread alive
                    }
                }
            } catch (Exception e) {
                final String err = e.getMessage();
                runOnUiThread(() -> discoverStatus.setText("搜索不可用: " + err + "（可手动输入）"));
            }
        }, "discovery").start();
    }

    private void upsertDevice(String label, String addr) {
        // Dedupe by addr: replace old label for same addr.
        String oldKey = null;
        for (Map.Entry<String, String> e : deviceAddrs.entrySet()) {
            if (addr.equals(e.getValue())) { oldKey = e.getKey(); break; }
        }
        if (oldKey != null) {
            deviceItems.remove(oldKey);
            deviceAddrs.remove(oldKey);
        }
        if (!deviceAddrs.containsKey(label)) {
            deviceAddrs.put(label, addr);
            deviceItems.add(label);
            adapter.notifyDataSetChanged();
        }
        discoverStatus.setText("已发现 " + deviceItems.size() + " 台车机，点选连接");
        // Auto-fill first discovered device if input is empty.
        if (ipInput.getText().toString().trim().isEmpty()) ipInput.setText(addr);
        // ponytail: auto-start desktop casting once when a car is found; ceiling = starts on discovery (may surprise if unwanted); upgrade path = user toggle.
        if (!mirroring && !autoRequested && ipInput.getText().toString().trim().length() > 0) {
            autoRequested = true;
            status.setText("已发现车机，自动连接桌面投屏…");
            startDesktop();
        }
    }

    private void stopDiscovery() {
        discovering = false;
        DatagramSocket s = discoverySocket;
        discoverySocket = null;
        if (s != null) s.close();
    }

    private void requestCapture() {
        String addr = ipInput.getText().toString().trim();
        String host = addr;
        int port = 5000;
        int colon = addr.lastIndexOf(':');
        if (colon > 0) {
            host = addr.substring(0, colon);
            try { port = Integer.parseInt(addr.substring(colon + 1).trim()); } catch (NumberFormatException ignored) { }
        }
        if (host.isEmpty()) { status.setText("请先选择或输入车机地址"); return; }

        pendingHost = host;
        pendingPort = port;
        pendingQuality = clampQuality(selectedQuality);
        pendingMaxSize = clampMaxSize(selectedMaxSize);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAST_ADDR, addr).apply();

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        status.setText("请求录屏权限…");
    }

    private void startDesktop() {
        String addr = ipInput.getText().toString().trim();
        String host = addr;
        int port = 5000;
        int colon = addr.lastIndexOf(':');
        if (colon > 0) {
            host = addr.substring(0, colon);
            try { port = Integer.parseInt(addr.substring(colon + 1).trim()); } catch (NumberFormatException ignored) { }
        }
        if (host.isEmpty()) { status.setText("请先选择或输入车机地址"); return; }
        int quality = clampQuality(selectedQuality);
        int maxSize = clampMaxSize(selectedMaxSize);

        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAST_ADDR, addr).apply();
        stopService(new Intent(this, CaptureService.class));

        Intent svc = new Intent(this, DesktopService.class);
        svc.setAction(DesktopService.ACTION_START);
        svc.putExtra(DesktopService.EXTRA_HOST, host);
        svc.putExtra(DesktopService.EXTRA_PORT, port);
        svc.putExtra(DesktopService.EXTRA_QUALITY, quality);
        svc.putExtra(DesktopService.EXTRA_MAX_SIZE, maxSize);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
        setMirroring(true, "桌面投屏中 -> " + host + ":" + port + "（后台启动应用，不占手机）");
        Toast.makeText(this, "桌面投屏已启动：车机显示自绘桌面，点应用后台运行", Toast.LENGTH_LONG).show();
    }

    private static int clampQuality(int q) { return Math.max(10, Math.min(100, q)); }
    private static int clampMaxSize(int s) { return Math.max(480, Math.min(1080, s)); }

    private void bindPresetButtons() {
        bindChoice(new int[]{R.id.res_480, R.id.res_720, R.id.res_1080}, new int[]{480, 720, 1080}, selectedMaxSize, v -> selectedMaxSize = v);
        bindChoice(new int[]{R.id.q_low, R.id.q_mid, R.id.q_high}, new int[]{40, 55, 75}, selectedQuality, v -> selectedQuality = v);
    }

    private interface IntConsumer { void accept(int v); }
    private void bindChoice(int[] ids, int[] values, int selected, IntConsumer onPick) {
        for (int i = 0; i < ids.length; i++) {
            final int idx = i;
            Button b = (Button) findViewById(ids[i]);
            applyChoiceStyle(b, values[i] == selected);
            b.setOnClickListener(v -> {
                onPick.accept(values[idx]);
                for (int j = 0; j < ids.length; j++) applyChoiceStyle((Button) findViewById(ids[j]), j == idx);
            });
        }
    }
    private void applyChoiceStyle(Button b, boolean on) {
        b.setBackgroundColor(on ? 0xFF1976D2 : 0xFF2A3342);
        b.setTextColor(on ? 0xFFFFFFFF : 0xFF9AA7B4);
    }

    private void checkPermissions(boolean manual) {
        boolean notifOk = true;
        if (Build.VERSION.SDK_INT >= 24) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            notifOk = nm == null || nm.areNotificationsEnabled();
        }
        if (Build.VERSION.SDK_INT >= 33) {
            notifOk = notifOk && checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        boolean accOk = isAccessibilityEnabled();
        boolean battOk = isIgnoringBattery();

        // ponytail: auto-check skips notification (runtime request already fired) and only nags on actionable gaps.
        boolean needPrompt = manual || !accOk || !battOk;
        if (!needPrompt) return;

        StringBuilder sb = new StringBuilder();
        sb.append(notifOk ? "✅ " : "❌ ").append("通知权限").append(notifOk ? "：已开启" : "：未开启（前台服务通知可能被隐藏）").append("\n");
        sb.append(accOk ? "✅ " : "❌ ").append("无障碍控制").append(accOk ? "：已开启" : "：未开启（车机触控回传不可用）").append("\n");
        sb.append(battOk ? "✅ " : "⚠️ ").append("电池优化白名单").append(battOk ? "：已忽略" : "：未忽略（后台可能被杀）").append("\n");
        sb.append("⚠️ 后台弹出界面：需在应用权限中手动允许（桌面投屏后台启动应用需要，MIUI/ColorOS/vivo 等机型）");
        if (!manual) sb.append("\n\n检测到权限未授权，建议先处理，否则桌面投屏可能回退到手机前台。");

        new AlertDialog.Builder(this)
                .setTitle("权限检查")
                .setMessage(sb.toString())
                .setPositiveButton("应用设置", (d, w) -> openAppSettings())
                .setNeutralButton("无障碍设置", (d, w) -> openAccessibilitySettings())
                .setNegativeButton(manual ? "关闭" : "稍后", null)
                .show();
    }

    private boolean isAccessibilityEnabled() {
        try {
            int enabled = Settings.Secure.getInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String services = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(services)) return false;
            String me = new ComponentName(this, ControlAccessibilityService.class).flattenToString().toLowerCase();
            for (String s : services.split(":")) if (s.toLowerCase().equals(me)) return true;
            // also accept short form
            String shortName = getPackageName().toLowerCase() + "/.ControlAccessibilityService".toLowerCase();
            for (String s : services.split(":")) if (s.toLowerCase().equals(shortName)) return true;
            return services.toLowerCase().contains("controlaccessibilityservice");
        } catch (Exception e) { return false; }
    }

    private boolean isIgnoringBattery() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) { return true; }
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) { Toast.makeText(this, "无法打开应用设置", Toast.LENGTH_SHORT).show(); }
    }

    private void openAccessibilitySettings() {
        try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        catch (Exception e) { Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show(); }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            status.setText("未授权录屏");
            return;
        }
        Intent svc = new Intent(this, CaptureService.class);
        svc.setAction(CaptureService.ACTION_START);
        svc.putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode);
        svc.putExtra(CaptureService.EXTRA_RESULT_DATA, data);
        svc.putExtra(CaptureService.EXTRA_HOST, pendingHost);
        svc.putExtra(CaptureService.EXTRA_PORT, pendingPort);
        svc.putExtra(CaptureService.EXTRA_QUALITY, pendingQuality);
        svc.putExtra(CaptureService.EXTRA_MAX_SIZE, pendingMaxSize);
        startService(svc);
        setMirroring(true, "投屏中 -> " + pendingHost + ":" + pendingPort + " (q=" + pendingQuality + ", max=" + pendingMaxSize + ")");
        Toast.makeText(this, "投屏已启动，可点上方应用图标打开其他应用", Toast.LENGTH_LONG).show();
    }
}
