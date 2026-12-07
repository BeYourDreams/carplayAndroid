package com.car.cast.sender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public class CaptureService extends Service {
    public static final String ACTION_START = "com.car.cast.sender.START";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_QUALITY = "quality";
    public static final String EXTRA_MAX_SIZE = "maxSize";

    private static final String CHANNEL_ID = "carcast";
    private static final int NOTIF_ID = 1;
    private static final byte TYPE_VIDEO = 0x01;
    private static final byte TYPE_CTRL = 0x02;
    private static final byte TYPE_META = 0x03;

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean running;
    private volatile boolean paused;
    private HandlerThread thread;
    private Handler handler;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Socket socket;
    private DataOutputStream out;
    private DataInputStream in;
    private int quality = 55;
    private int maxSize = 960;
    private final DirectByteArrayOutputStream jpegBuf = new DirectByteArrayOutputStream(256 * 1024);

    static class DirectByteArrayOutputStream extends ByteArrayOutputStream {
        DirectByteArrayOutputStream(int size) { super(size); }
        byte[] buf() { return buf; }
        int len() { return count; }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;
        startForegroundNotif();

        final int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        final Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        final String host = intent.getStringExtra(EXTRA_HOST);
        final int port = intent.getIntExtra(EXTRA_PORT, 5000);
        quality = Math.max(10, Math.min(100, intent.getIntExtra(EXTRA_QUALITY, 55)));
        maxSize = Math.max(480, Math.min(1920, intent.getIntExtra(EXTRA_MAX_SIZE, 960)));

        stopCapture();
        running = true;
        paused = false;
        thread = new HandlerThread("carcast-cap");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> startCapture(resultCode, resultData, host, port));
        return START_STICKY;
    }

    private void startCapture(int resultCode, Intent resultData, String host, int port) {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(256 * 1024);
            out = new DataOutputStream(socket.getOutputStream());
            in = new DataInputStream(socket.getInputStream());
            new Thread(this::controlLoop, "carcast-ctrl").start();

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, resultData);
            if (projection == null) throw new IOException("MediaProjection null");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { running = false; }
            }, handler);

            DisplayMetrics dm = new DisplayMetrics();
            ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
            int srcW = dm.widthPixels;
            int srcH = dm.heightPixels;
            float scale = Math.min(1f, (float) maxSize / (float) Math.max(srcW, srcH));
            int outW = makeEven(Math.max(320, Math.round(srcW * scale)));
            int outH = makeEven(Math.max(240, Math.round(srcH * scale)));

            imageReader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(reader -> onImage(reader), handler);
            virtualDisplay = projection.createVirtualDisplay(
                    "carcast", outW, outH, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, handler);
        } catch (Exception e) {
            running = false;
            stopSelf();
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

    private void controlLoop() {
        try {
            MetaSender.set(this::sendMeta);
            while (running) {
                byte type = in.readByte();
                int len = in.readInt();
                if (len < 0 || len > 1024 * 1024) break;
                byte[] payload = new byte[len];
                in.readFully(payload);
                if (type == TYPE_CTRL) handleCtrl(new String(payload, "UTF-8"));
            }
        } catch (Exception ignored) {
            // socket closed or disconnected
        } finally {
            MetaSender.clear(this::sendMeta);
        }
    }

    private void handleCtrl(String cmd) {
        if (cmd == null) return;
        try {
            if (cmd.startsWith("TOUCH|")) {
                // TOUCH|DOWN|x|y  (normalized 0..10000)
                String[] p = cmd.split("\\|");
                if (p.length == 4) {
                    String action = p[1];
                    float nx = Integer.parseInt(p[2]) / 10000f;
                    float ny = Integer.parseInt(p[3]) / 10000f;
                    ControlAccessibilityService svc = ControlAccessibilityService.instance;
                    if (svc != null) svc.injectTouch(action, nx, ny);
                }
            } else if (cmd.startsWith("KEY|MEDIA_")) {
                String[] p = cmd.split("\\|");
                if (p.length == 3) handleMediaKey(p[1], p[2]);
            } else if (cmd.startsWith("KEY|")) {
                String[] p = cmd.split("\\|");
                if (p.length == 3) {
                    ControlAccessibilityService svc = ControlAccessibilityService.instance;
                    if (svc != null) svc.injectKey(p[1], p[2]);
                }
            } else if (cmd.startsWith("SEEK|")) {
                // ponytail: seek not wired to MediaSession seek (needs session token); ignored safely.
            } else if (cmd.startsWith("NAV|")) {
                // no-op: nav control is on phone side
            } else if (cmd.startsWith("QUALITY|")) {
                quality = Math.max(10, Math.min(100, Integer.parseInt(cmd.substring(8).trim())));
            } else if ("PAUSE".equals(cmd)) {
                paused = true;
            } else if ("RESUME".equals(cmd)) {
                paused = false;
            } else if ("PING".equals(cmd)) {
                sendCtrl("PONG");
            }
        } catch (Exception ignored) { }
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

    private void onImage(ImageReader reader) {
        if (!running) return;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            if (paused) return;
            if (!busy.compareAndSet(false, true)) return;
            try {
                Bitmap bmp = toBitmap(image);
                jpegBuf.reset();
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBuf);
                bmp.recycle();
                synchronized (this) {
                    if (out == null) return;
                    out.writeByte(TYPE_VIDEO);
                    out.writeInt(jpegBuf.len());
                    out.write(jpegBuf.buf(), 0, jpegBuf.len());
                    out.flush();
                }
            } finally {
                busy.set(false);
            }
        } catch (Throwable t) {
            running = false;
            stopSelf();
        } finally {
            if (image != null) image.close();
        }
    }

    private static Bitmap toBitmap(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int rowPadding = rowStride - pixelStride * image.getWidth();
        int bmpWidth = image.getWidth() + rowPadding / pixelStride;
        Bitmap bmp = Bitmap.createBitmap(bmpWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buffer);
        if (bmpWidth == image.getWidth()) return bmp;
        Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, image.getWidth(), image.getHeight());
        bmp.recycle();
        return cropped;
    }

    private static int makeEven(int v) { return (v % 2 == 0) ? v : v + 1; }

    private void startForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "CarPlayAndroid", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("CarPlayAndroid 投屏中")
                .setContentText("正在向车机发送屏幕画面")
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void stopCapture() {
        running = false;
        if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
        if (imageReader != null) { imageReader.close(); imageReader = null; }
        if (projection != null) { projection.stop(); projection = null; }
        synchronized (this) {
            if (out != null) { try { out.close(); } catch (IOException ignored) { } out = null; }
            if (in != null) { try { in.close(); } catch (IOException ignored) { } in = null; }
            if (socket != null) { try { socket.close(); } catch (IOException ignored) { } socket = null; }
        }
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
    }

    @Override
    public void onDestroy() {
        stopCapture();
        super.onDestroy();
    }
}
