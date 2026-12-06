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

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean running;
    private HandlerThread thread;
    private Handler handler;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Socket socket;
    private DataOutputStream out;
    private int quality = 55;
    private int maxSize = 960;
    // Reused to avoid per-frame GC pressure.
    private final DirectByteArrayOutputStream jpegBuf = new DirectByteArrayOutputStream(256 * 1024);

    /** Exposes internal buffer to avoid ByteArrayOutputStream.toByteArray() copy. */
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

            // maxImages=2 + acquireLatestImage() = keep only freshest frame.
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

    private void onImage(ImageReader reader) {
        if (!running) return;
        Image image = null;
        try {
            image = reader.acquireLatestImage(); // drops stale frames
            if (image == null) return;
            if (!busy.compareAndSet(false, true)) return; // sender behind -> drop
            try {
                Bitmap bmp = toBitmap(image);
                jpegBuf.reset();
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBuf);
                bmp.recycle();
                synchronized (this) {
                    if (out == null) return;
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
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "CarCast", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("CarCast 投屏中")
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
