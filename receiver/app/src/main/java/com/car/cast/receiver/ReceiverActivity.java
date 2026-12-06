package com.car.cast.receiver;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;

/**
 * Car head-unit receiver (minSdk 14 / Android 4.0).
 * Protocol: TCP, port 5000. Each frame = 4-byte big-endian length + JPEG bytes.
 * MJPEG keeps decoding on BitmapFactory so it runs on API 14 (no MediaCodec).
 */
public class ReceiverActivity extends Activity {
    public static final int PORT = 5000;

    private ImageView frameView;
    private View statusPanel;
    private TextView statusText;
    private TextView ipText;
    private volatile boolean running;
    private ServerSocket serverSocket;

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
    }

    @Override
    protected void onPause() {
        running = false;
        closeServer();
        super.onPause();
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(PORT);
            while (running) {
                showStatus("等待连接…\nWaiting for connection", true);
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
        try {
            client.setTcpNoDelay(true);
            in = new DataInputStream(client.getInputStream());
            while (running) {
                int len = in.readInt(); // 4-byte big-endian length
                if (len <= 0 || len > 5 * 1024 * 1024) throw new IOException("bad frame size: " + len);
                byte[] jpeg = new byte[len];
                in.readFully(jpeg);
                final Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                if (bmp == null) continue;
                runOnUiThread(() -> {
                    statusPanel.setVisibility(View.GONE);
                    frameView.setImageBitmap(bmp);
                });
            }
        } catch (IOException ignored) {
            // disconnect: fall back to accept loop
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            try { client.close(); } catch (IOException ignored) { }
        }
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
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private String getLocalIp() {
        // Works without extra permissions on most car units; falls back to WifiManager.
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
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
