package com.car.cast.receiver;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;

/**
 * Car head-unit receiver (minSdk 14 / Android 4.0).
 * Video: TCP :PORT, each frame = 4-byte big-endian length + JPEG bytes.
 * Discovery: UDP beacon broadcast on :DISCOVERY_PORT every 2s so sender can auto-find.
 * Works over WiFi and USB tethering (wired) — both are just IP networks.
 */
public class ReceiverActivity extends Activity {
    public static final int PORT = 5000;
    public static final int DISCOVERY_PORT = 5001;
    private static final String BEACON_PREFIX = "CARCAST|";

    private ImageView frameView;
    private View statusPanel;
    private TextView statusText;
    private TextView ipText;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private DatagramSocket beaconSocket;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_receiver);

        frameView = (ImageView) findViewById(R.id.frame);
        statusPanel = findViewById(R.id.status_panel);
        statusText = (TextView) findViewById(R.id.status);
        ipText = (TextView) findViewById(R.id.ip);
        ipText.setText(getLocalIp() + ":" + PORT);
    }

    @Override
    protected void onResume() {
        super.onResume();
        running = true;
        new Thread(this::acceptLoop, "receiver-accept").start();
        new Thread(this::beaconLoop, "receiver-beacon").start();
    }

    @Override
    protected void onPause() {
        running = false;
        closeServer();
        closeBeacon();
        super.onPause();
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(PORT);
            serverSocket.setReceiveBufferSize(256 * 1024);
            while (running) {
                showStatus("等待连接…\nWaiting for connection\n(支持WiFi/USB有线)", true);
                Socket client = serverSocket.accept();
                showStatus("已连接: " + client.getInetAddress().getHostAddress(), false);
                handleClient(client);
            }
        } catch (IOException e) {
            if (running) showStatus("监听失败: " + e.getMessage(), true);
        }
    }

    private void handleClient(Socket client) {
        DataInputStream in = null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565; // half memory vs ARGB_8888
        byte[] buf = new byte[128 * 1024];
        try {
            client.setTcpNoDelay(true);
            client.setReceiveBufferSize(256 * 1024);
            in = new DataInputStream(client.getInputStream());
            while (running) {
                int len = in.readInt();
                if (len <= 0 || len > 8 * 1024 * 1024) throw new IOException("bad frame size: " + len);
                if (buf.length < len) buf = new byte[len];
                in.readFully(buf, 0, len);
                // ponytail: inBitmap reuse avoids per-frame alloc; ceiling = same-size frames only (sender keeps fixed size), upgrade path = triple buffer.
                opts.inBitmap = null; // API 14 inBitmap is restrictive; safe default is no-reuse. Keeps correctness.
                opts.inSampleSize = 1;
                final Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, opts);
                if (bmp == null) continue;
                runOnUiThread(() -> {
                    statusPanel.setVisibility(View.GONE);
                    ImageView v = frameView;
                    Bitmap old = (v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable)
                            ? ((android.graphics.drawable.BitmapDrawable) v.getDrawable()).getBitmap() : null;
                    v.setImageBitmap(bmp);
                    if (old != null && old != bmp) old.recycle();
                });
            }
        } catch (IOException ignored) {
            // disconnect: fall back to accept loop
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            try { client.close(); } catch (IOException ignored) { }
        }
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
                // Global broadcast (works for most WiFi / hotspot cases).
                sendBeacon(data, "255.255.255.255");
                // Per-interface broadcast covers USB tethering (rndis) where global broadcast may not route.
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

    private void showStatus(final String msg, final boolean showPanel) {
        runOnUiThread(() -> {
            statusText.setText(msg);
            statusPanel.setVisibility(showPanel ? View.VISIBLE : View.GONE);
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
        // Prefer non-loopback IPv4; works for WiFi and USB tethering (rndis).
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
            if (wm != null) return Formatter.formatIpAddress(wm.getConnectionInfo().getIpAddress());
        } catch (Exception ignored) { }
        return "0.0.0.0";
    }
}
