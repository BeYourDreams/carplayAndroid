package com.car.cast.sender;

import android.app.ActivityOptions;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CarLife-like self-drawn desktop: renders a launcher and streams it to the receiver.
 * Apps can be launched on a VirtualDisplay (API 26+) so the phone screen stays free.
 */
public class DesktopService extends Service {
    public static volatile DesktopService instance; // 供前台代理 Activity 拿到服务引用
    public static final String ACTION_START = "com.car.cast.sender.DESKTOP_START";
    public static final String ACTION_STOP = "com.car.cast.sender.DESKTOP_STOP";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_MAX_SIZE = "maxSize";
    public static final String EXTRA_QUALITY = "quality";

    private static final String CHANNEL_ID = "carcast_desktop";
    private static final int NOTIF_ID = 3;
    private static final byte TYPE_VIDEO = 0x01;
    private static final byte TYPE_CTRL = 0x02;
    private static final byte TYPE_META = 0x03;
    public static final String EXTRA_MAX_FPS = "maxFps";

    private static final int W = 1280;
    private static final int H = 720;
    private static final long IDLE_INTERVAL_MS = 500; // ponytail: idle cap saves CPU/bandwidth; ceiling = fixed threshold, not motion-detected; upgrade path = dirty-rect/motion score.

    private volatile boolean running;
    private volatile boolean inLauncher = true;
    private volatile boolean inAllApps = false;
    private volatile int allAppsPage = 0;
    private volatile long lastFrameMs;
    private volatile long lastSendMs;
    private Socket socket;
    private DataOutputStream out;
    private DataInputStream in;
    private int quality = 60;
    private int maxSize = 1280;
    private int maxFps = 60; // upper bound from sender setting
    private int vdW, vdH, vdDpi; // geometry of the live VirtualDisplay

    private HandlerThread capThread;
    private Handler capHandler;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Bitmap captureBitmap; // reused across frames
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final DirectByteArrayOutputStream jpegBuf = new DirectByteArrayOutputStream(256 * 1024);

    private final List<AppEntry> homeEntries = new ArrayList<AppEntry>();
    private List<AppEntry> installedApps = new ArrayList<AppEntry>();
    private int vdDisplayId = -1;
    private volatile AppEntry pendingLaunch; // 待前台代理执行的启动请求

    static class DirectByteArrayOutputStream extends ByteArrayOutputStream {
        DirectByteArrayOutputStream(int size) { super(size); }
        byte[] buf() { return buf; }
        int len() { return count; }
    }

    static class AppEntry {
        String label;
        String icon; // emoji
        Intent intent;
        AppEntry(String label, String icon, Intent intent) { this.label = label; this.icon = icon; this.intent = intent; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (!ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;
        startForegroundNotif();
        final String host = intent.getStringExtra(EXTRA_HOST);
        final int port = intent.getIntExtra(EXTRA_PORT, 5000);
        quality = Math.max(10, Math.min(100, intent.getIntExtra(EXTRA_QUALITY, 60)));
        maxSize = Math.max(480, Math.min(1920, intent.getIntExtra(EXTRA_MAX_SIZE, 1280)));
        maxFps = Math.max(5, Math.min(60, intent.getIntExtra(EXTRA_MAX_FPS, 60)));
        stopDesktop();
        running = true;
        inLauncher = true;
        inAllApps = false;
        allAppsPage = 0;
        buildHomeEntries();
        new Thread(() -> runDesktop(host, port), "carcast-desktop").start();
        return START_STICKY;
    }

    private void runDesktop(String host, int port) {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(256 * 1024);
            out = new DataOutputStream(socket.getOutputStream());
            in = new DataInputStream(socket.getInputStream());
            sendLauncherFrame();
            controlLoop();
        } catch (Exception ignored) {
        } finally {
            running = false;
            stopSelf();
        }
    }

    private void controlLoop() {
        try {
            MetaSender.set(this::sendMeta);
            while (running) {
                byte type = in.readByte();
                int len = in.readInt();
                if (len < 0 || len > 1024 * 1024) break;
                byte[] payload = new byte[len];
                in.readFully(payload);
                if (type != TYPE_CTRL) continue;
                handleCtrl(new String(payload, "UTF-8"));
            }
        } catch (Exception ignored) { }
        finally { MetaSender.clear(this::sendMeta); }
    }

    private void handleCtrl(String cmd) {
        if (cmd == null) return;
        try {
            if (cmd.startsWith("TOUCH|")) {
                String[] p = cmd.split("\\|");
                if (p.length != 4) return;
                String action = p[1];
                float nx = Integer.parseInt(p[2]) / 10000f;
                float ny = Integer.parseInt(p[3]) / 10000f;
                onTouch(action, nx, ny);
            } else if (cmd.startsWith("KEY|MEDIA_")) {
                String[] p = cmd.split("\\|");
                if (p.length == 3) handleMediaKey(p[1], p[2]);
            } else if (cmd.startsWith("KEY|")) {
                String[] p = cmd.split("\\|");
                if (p.length == 3) onKey(p[1], p[2]);
            } else if (cmd.startsWith("SEEK|")) {
                // ignored
            } else if (cmd.startsWith("NAV|")) {
                handleNav(cmd.substring(4).trim());
            } else if ("PING".equals(cmd)) {
                sendCtrl("PONG");
            }
        } catch (Exception ignored) { }
    }

    private void onTouch(String action, float nx, float ny) {
        if (inLauncher) {
            if (!"UP".equals(action)) return; // launcher acts on UP only
            handleLauncherTap(nx, ny);
        } else {
            injectTouchToVirtualDisplay(action, nx, ny);
        }
    }

    private void injectTouchToVirtualDisplay(String action, float nx, float ny) {
        ControlAccessibilityService svc = ControlAccessibilityService.instance;
        if (svc == null) { toast("请先开启 CarPlayAndroid 无障碍服务"); return; }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || vdDisplayId < 0) {
            toast("当前系统不支持后台触控(需 Android 11+)");
            return;
        }
        svc.injectTouchOnDisplay(action, nx, ny, vdDisplayId);
    }

    private void handleNav(String action) {
        if ("LAUNCH".equals(action)) { launchNavApp(); return; }
        // no mirror mode: zoom/overview gestures have no real-screen target
    }

    private void launchNavApp() {
        // ponytail: car-side nav tap launches phone nav; ceiling = no destination sync; upgrade path = NAV|DEST payload.
        Intent intent = navIntent();
        if (intent == null) { toast("未找到地图应用"); return; }
        launchEntry(new AppEntry("导航", "🧭", intent));
    }

    private void handleMediaKey(String key, String action) {
        if (!"DOWN".equals(action)) return;
        int kc;
        if ("MEDIA_PLAY_PAUSE".equals(key)) kc = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        else if ("MEDIA_NEXT".equals(key)) kc = android.view.KeyEvent.KEYCODE_MEDIA_NEXT;
        else if ("MEDIA_PREV".equals(key) || "MEDIA_PREVIOUS".equals(key)) kc = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        else return;
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, kc, 0));
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, kc, 0));
        } catch (Exception ignored) { }
    }

    private void onKey(String key, String action) {
        if (!"BACK".equals(key) || !"UP".equals(action)) return;
        if (inLauncher) {
            if (inAllApps) { inAllApps = false; sendLauncherFrame(); }
            return;
        }
        // mirror/app -> back to launcher (desktop is the home)
        showLauncher();
    }

    private void handleLauncherTap(float nx, float ny) {
        if (inAllApps) { handleAllAppsTap(nx, ny); return; }
        int cols = 4, rows = 2;
        float marginX = 80f / W, marginY = 150f / H;
        float gridW = 1f - marginX * 2;
        float gridH = 1f - marginY - 90f / H;
        int col = (int) ((nx - marginX) / gridW * cols);
        int row = (int) ((ny - marginY) / gridH * rows);
        if (col < 0 || col >= cols || row < 0 || row >= rows) return;
        int idx = row * cols + col;
        if (idx < 0 || idx >= homeEntries.size()) return;
        AppEntry e = homeEntries.get(idx);
        if ("__ALL__".equals(e.label)) { showAllApps(); return; }
        if (e.intent != null) launchEntry(e);
    }

    private void handleAllAppsTap(float nx, float ny) {
        // bottom bar: back / prev / next
        if (ny > 0.88f) {
            if (nx < 0.33f) { inAllApps = false; sendLauncherFrame(); }
            else if (nx < 0.66f) { if (allAppsPage > 0) { allAppsPage--; sendLauncherFrame(); } }
            else { int per = 8; if ((allAppsPage + 1) * per < installedApps.size()) { allAppsPage++; sendLauncherFrame(); } }
            return;
        }
        int cols = 4, rows = 2, per = cols * rows;
        float marginX = 80f / W, marginY = 140f / H;
        float gridW = 1f - marginX * 2;
        float gridH = 0.86f - marginY;
        int col = (int) ((nx - marginX) / gridW * cols);
        int row = (int) ((ny - marginY) / gridH * rows);
        if (col < 0 || col >= cols || row < 0 || row >= rows) return;
        int idx = allAppsPage * per + row * cols + col;
        if (idx < 0 || idx >= installedApps.size()) return;
        launchEntry(installedApps.get(idx));
    }

    private void launchEntry(AppEntry e) {
        if (Build.VERSION.SDK_INT < 26) {
            // no virtual display launch; fall back to normal launch
            try { e.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(e.intent); toast("已在手机上启动: " + e.label); }
            catch (Exception ex) { toast("启动失败: " + e.label); }
            return;
        }
        launchOnVirtualDisplay(e);
    }

    private void launchOnVirtualDisplay(AppEntry e) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) { showLauncher(); return; }
        // 必做项：不在后台直接 createVirtualDisplay + startActivity。
        // HyperOS 2 / Android 14+ 会拦截后台进程创建虚拟屏，提示"后台虚拟屏不可用"。
        // 先拉起透明的前台代理 Activity，由它在前台上下文中完成虚拟屏创建与目标 App 启动。
        pendingLaunch = e;
        Intent proxy = new Intent(this, VirtualDisplayLauncherActivity.class);
        proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(proxy);
        } catch (Exception ex) {
            pendingLaunch = null;
            fallbackForeground(e, "后台虚拟屏不可用");
        }
    }

    /** 由前台代理 Activity 在 onResume 中调用。 */
    void consumePendingLaunchOnVirtualDisplay() {
        AppEntry e = pendingLaunch;
        pendingLaunch = null;
        if (e != null) doLaunchOnVirtualDisplay(e);
    }

    /** 真正执行：在有前台 Activity 的进程上下文中创建虚拟屏并把目标 App 启动上去。 */
    private void doLaunchOnVirtualDisplay(AppEntry e) {
        try {
            VdGeometry g = new VdGeometry(maxSize);
            ensureVirtualDisplay(g);
            vdDisplayId = virtualDisplay.getDisplay().getDisplayId();
            inLauncher = false;
            inAllApps = false;
            lastFrameMs = 0; // first frame goes out immediately
            lastSendMs = System.currentTimeMillis(); // start in active mode, not idle-backoff

            Intent launch = new Intent(e.intent);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(vdDisplayId);
            startActivity(launch, opts.toBundle());
        } catch (Exception ex) {
            stopVirtualDisplay();
            inLauncher = true;
            fallbackForeground(e, "后台虚拟屏不可用");
            sendLauncherFrame();
        }
    }

    private void fallbackForeground(AppEntry e, String reason) {
        try {
            Intent launch = new Intent(e.intent);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
            toast(reason + "，已在手机前台启动: " + e.label + "（请在发送端“权限检查”中允许后台弹出界面 / 关闭电池优化）");
        } catch (Exception ex2) {
            toast("启动失败: " + e.label);
        }
    }

    // ponytail: VD is fixed to a car-friendly 16:9 landscape at a preset long-side; ceiling = ignores phone orientation/DPI, fits nav UIs but not every portrait app; upgrade path = per-app geometry or letterbox to source aspect.
    private void ensureVirtualDisplay(VdGeometry g) throws IOException {
        if (virtualDisplay != null && vdW == g.w && vdH == g.h && vdDpi == g.dpi) return; // reuse: re-launching onto the same VD just raises the app there
        stopVirtualDisplay();
        if (capThread == null) {
            capThread = new HandlerThread("carcast-vd");
            capThread.start();
            capHandler = new Handler(capThread.getLooper());
        }
        imageReader = ImageReader.newInstance(g.w, g.h, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(reader -> onImage(reader), capHandler);
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        virtualDisplay = dm.createVirtualDisplay("carcast-vd", g.w, g.h, g.dpi, imageReader.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC);
        if (virtualDisplay == null || virtualDisplay.getDisplay() == null) throw new IOException("VirtualDisplay null");
        vdW = g.w; vdH = g.h; vdDpi = g.dpi;
    }

    private void onImage(ImageReader reader) {
        if (!running) return;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            // Car is showing the launcher: still drain the queue (not draining stalls the app's producer).
            if (inLauncher) return;
            long now = System.currentTimeMillis();
            long minInterval = 1000L / Math.max(1, maxFps); // upper limit from sender setting (max 60)
            // Adaptive: when no frame was sent recently the screen is likely idle, back off to save CPU/bandwidth.
            long interval = (now - lastSendMs > 1000) ? Math.max(minInterval, IDLE_INTERVAL_MS) : minInterval;
            if (now - lastFrameMs < interval) return;
            if (!busy.compareAndSet(false, true)) return;
            try {
                Bitmap bmp = toBitmap(image); // reuses captureBitmap when rowStride == width*4
                lastFrameMs = now;
                jpegBuf.reset();
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBuf);
                sendVideoFrame(jpegBuf.buf(), jpegBuf.len());
                lastSendMs = System.currentTimeMillis();
            } finally {
                busy.set(false);
            }
        } catch (Throwable t) {
            running = false;
        } finally {
            if (image != null) image.close();
        }
    }

    // ponytail: reuses one Bitmap to avoid a per-frame alloc+GC; ceiling = rowStride must equal width*4 (true for our 32-aligned VD width); upgrade path = Bitmap.copyPixelsFromBuffer into a pre-sized Bitmap after reconfigure.
    private Bitmap toBitmap(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowPadding = rowStride - pixelStride * width;
        if (rowPadding == 0) {
            if (captureBitmap == null || captureBitmap.getWidth() != width || captureBitmap.getHeight() != height) {
                if (captureBitmap != null) captureBitmap.recycle();
                captureBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            }
            buffer.rewind();
            captureBitmap.copyPixelsFromBuffer(buffer);
            return captureBitmap;
        }
        int bmpWidth = width + rowPadding / pixelStride;
        Bitmap bmp = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buffer);
        Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, width, height);
        bmp.recycle();
        return cropped;
    }

    // Keep the virtual display (and the app on it) alive so nav/audio continue in the background
    // instead of Android moving the activity back onto the phone screen.
    // ponytail: ceiling = the background app keeps rendering, so it still costs CPU/battery; upgrade path = VirtualDisplay.setSurface(null) while idle (may pause the activity).
    private void showLauncher() {
        inLauncher = true;
        inAllApps = false;
        sendLauncherFrame();
    }

    private void showAllApps() {
        if (installedApps.isEmpty()) loadInstalledApps();
        inAllApps = true;
        allAppsPage = 0;
        sendLauncherFrame();
    }

    private void buildHomeEntries() {
        homeEntries.clear();
        homeEntries.add(new AppEntry("导航", "🧭", navIntent()));
        homeEntries.add(new AppEntry("音乐", "🎵", musicIntent()));
        homeEntries.add(new AppEntry("电话", "📞", new Intent(Intent.ACTION_DIAL)));
        homeEntries.add(new AppEntry("微信", "💬", pkgIntent(new String[]{"com.tencent.mm", "com.tencent.mobileqq"})));
        homeEntries.add(new AppEntry("浏览器", "🌐", new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.baidu.com"))));
        homeEntries.add(new AppEntry("视频", "▶", pkgIntent(new String[]{"com.qiyi.video", "com.tencent.qqlive", "com.youku.phone", "tv.danmaku.bili", "com.ss.android.ugc.aweme"})));
        homeEntries.add(new AppEntry("__MIRROR__", "📱", null)); // hint tile
        homeEntries.add(new AppEntry("__ALL__", "▦", null));
    }

    private Intent navIntent() {
        // ponytail: prefer installed nav app for real in-app nav; geo intent is the universal fallback.
        Intent i = pkgIntent(new String[]{
                "com.autonavi.minimap",        // 高德
                "com.baidu.BaiduMap",          // 百度
                "com.tencent.map",             // 腾讯
                "com.google.android.apps.maps" // Google
        });
        if (i != null) return i;
        Intent geo = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="));
        geo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return geo;
    }

    private Intent musicIntent() {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_APP_MUSIC);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    private Intent pkgIntent(String[] pkgs) {
        for (String pkg : pkgs) {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); return i; }
        }
        return null;
    }

    private void loadInstalledApps() {
        installedApps = new ArrayList<AppEntry>();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> infos = getPackageManager().queryIntentActivities(q, 0);
            Collections.sort(infos, (a, b) -> {
                String la = String.valueOf(a.loadLabel(getPackageManager()));
                String lb = String.valueOf(b.loadLabel(getPackageManager()));
                return la.compareToIgnoreCase(lb);
            });
            for (ResolveInfo ri : infos) {
                String label = String.valueOf(ri.loadLabel(getPackageManager()));
                Intent launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_LAUNCHER);
                launch.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                installedApps.add(new AppEntry(label, "●", launch));
            }
        } catch (Exception ignored) { }
    }

    private void sendLauncherFrame() {
        try {
            Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            drawLauncher(c);
            jpegBuf.reset();
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBuf);
            bmp.recycle();
            sendVideoFrame(jpegBuf.buf(), jpegBuf.len());
        } catch (Exception ignored) { }
    }

    private void drawLauncher(Canvas c) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        // background
        p.setShader(new LinearGradient(0, 0, 0, H, Color.parseColor("#111318"), Color.parseColor("#1A2230"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(null);

        // header
        p.setColor(Color.parseColor("#4FC3F7"));
        p.setTextSize(26);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        c.drawText("CarPlayAndroid", 60, 58, p);
        p.setColor(Color.parseColor("#E6EAF0"));
        p.setTextSize(44);
        c.drawText(inAllApps ? "全部应用" : "车载桌面", 60, 108, p);

        p.setColor(Color.parseColor("#9AA7B4"));
        p.setTextSize(22);
        String hint = inAllApps ? "点按启动（后台运行，不占手机）  ·  右下角下一页" : "点应用在虚拟屏后台运行，不占手机";
        c.drawText(hint, 400, 100, p);

        if (inAllApps) drawAllApps(c, p); else drawHome(c, p);
    }

    private void drawHome(Canvas c, Paint p) {
        int cols = 4, rows = 2;
        float marginX = 80, marginTop = 150, marginBottom = 90;
        float gridW = W - marginX * 2;
        float gridH = H - marginTop - marginBottom;
        float cellW = gridW / cols;
        float cellH = gridH / rows;
        for (int i = 0; i < homeEntries.size() && i < cols * rows; i++) {
            int row = i / cols, col = i % cols;
            float x = marginX + col * cellW;
            float y = marginTop + row * cellH;
            drawTile(c, p, x + 12, y + 12, cellW - 24, cellH - 24, homeEntries.get(i));
        }
        // footer
        p.setColor(Color.parseColor("#6B7785"));
        p.setTextSize(20);
        String foot = Build.VERSION.SDK_INT >= 26 ? "后台虚拟屏模式可用（不占手机）" : "当前系统版本较低：应用将在手机前台启动";
        c.drawText(foot, 60, H - 30, p);
    }

    private void drawAllApps(Canvas c, Paint p) {
        int cols = 4, rows = 2, per = cols * rows;
        float marginX = 80, marginTop = 140, bottomBar = H * 0.88f;
        float gridW = W - marginX * 2;
        float gridH = bottomBar - marginTop - 10;
        float cellW = gridW / cols;
        float cellH = gridH / rows;
        int start = allAppsPage * per;
        for (int i = 0; i < per && start + i < installedApps.size(); i++) {
            int row = i / cols, col = i % cols;
            float x = marginX + col * cellW;
            float y = marginTop + row * cellH;
            drawTile(c, p, x + 12, y + 12, cellW - 24, cellH - 24, installedApps.get(start + i));
        }
        // bottom bar
        drawButton(c, p, 60, bottomBar + 10, 280, 64, "返回");
        drawButton(c, p, W / 2f - 140, bottomBar + 10, 280, 64, "上一页");
        drawButton(c, p, W - 340, bottomBar + 10, 280, 64, "下一页");
        p.setColor(Color.parseColor("#9AA7B4"));
        p.setTextSize(20);
        String info = (start + 1) + "-" + Math.min(start + per, installedApps.size()) + " / " + installedApps.size();
        c.drawText(info, W / 2f - 40, bottomBar - 6, p);
    }

    private void drawTile(Canvas c, Paint p, float x, float y, float w, float h, AppEntry e) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.parseColor("#243042"));
        c.drawRoundRect(new RectF(x, y, x + w, y + h), 22, 22, p);
        p.setColor(Color.parseColor("#3A4A5E"));
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2);
        c.drawRoundRect(new RectF(x, y, x + w, y + h), 22, 22, p);
        p.setStyle(Paint.Style.FILL);

        String icon = e.icon;
        String label = e.label;
        if ("__ALL__".equals(label)) label = "全部应用";
        if ("__MIRROR__".equals(label)) { label = "手机端"; icon = "📱"; }

        p.setColor(Color.WHITE);
        p.setTextSize(44);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(icon, x + w / 2f, y + h * 0.45f, p);
        p.setColor(Color.parseColor("#E6EAF0"));
        p.setTextSize(26);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
        String show = label.length() > 8 ? label.substring(0, 8) + "…" : label;
        c.drawText(show, x + w / 2f, y + h * 0.75f, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private void drawButton(Canvas c, Paint p, float x, float y, float w, float h, String text) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.parseColor("#2E3B4E"));
        c.drawRoundRect(new RectF(x, y, x + w, y + h), 16, 16, p);
        p.setColor(Color.parseColor("#E6EAF0"));
        p.setTextSize(24);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(text, x + w / 2f, y + h * 0.62f, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private void sendVideoFrame(byte[] data, int len) throws IOException {
        synchronized (this) {
            if (out == null) return;
            out.writeByte(TYPE_VIDEO);
            out.writeInt(len);
            out.write(data, 0, len);
            out.flush();
        }
    }

    private void sendMeta(String json) {
        try {
            byte[] payload = json.getBytes("UTF-8");
            synchronized (this) {
                if (out == null) return;
                out.writeByte(TYPE_META);
                out.writeInt(payload.length);
                out.write(payload);
                out.flush();
            }
        } catch (Exception ignored) { }
    }

    private void sendCtrl(String msg) {
        try {
            byte[] payload = msg.getBytes("UTF-8");
            synchronized (this) {
                if (out == null) return;
                out.writeByte(TYPE_CTRL);
                out.writeInt(payload.length);
                out.write(payload);
                out.flush();
            }
        } catch (Exception ignored) { }
    }

    private void toast(final String msg) {
        Handler h = new Handler(getMainLooper());
        h.post(() -> Toast.makeText(DesktopService.this, msg, Toast.LENGTH_LONG).show());
    }

    private void startForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "CarPlayAndroid Desktop", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("CarPlayAndroid 桌面投屏中")
                .setContentText("自绘桌面投射到车机")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build();
        // ponytail: dataSync fits network streaming; ceiling = Play review for type, sideload ok.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void stopVirtualDisplay() {
        if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
        if (imageReader != null) { imageReader.close(); imageReader = null; }
        if (capThread != null) { capThread.quitSafely(); capThread = null; capHandler = null; }
        if (captureBitmap != null) { captureBitmap.recycle(); captureBitmap = null; }
        vdDisplayId = -1;
        vdW = vdH = vdDpi = 0;
        lastFrameMs = 0;
        lastSendMs = 0;
        busy.set(false);
    }

    private void stopDesktop() {
        running = false;
        stopVirtualDisplay();
        synchronized (this) {
            if (out != null) { try { out.close(); } catch (IOException ignored) { } out = null; }
            if (in != null) { try { in.close(); } catch (IOException ignored) { } in = null; }
            if (socket != null) { try { socket.close(); } catch (IOException ignored) { } socket = null; }
        }
    }

    @Override
    public void onDestroy() {
        stopDesktop();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
