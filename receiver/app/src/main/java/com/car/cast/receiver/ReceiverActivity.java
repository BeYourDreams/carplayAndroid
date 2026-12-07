package com.car.cast.receiver;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.drawable.BitmapDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.content.Intent;
import android.text.format.Formatter;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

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
import java.util.Collections;

/**
 * Car head-unit receiver (minSdk 14 / Android 4.0).
 * Video: TCP :PORT. Discovery: UDP beacon :DISCOVERY_PORT.
 *
 * Frame protocol (both directions):
 *   [1 byte type][4 bytes big-endian payload length][payload]
 *   type 0x01 = VIDEO (sender->receiver), payload = JPEG bytes
 *   type 0x02 = CTRL  (receiver->sender), payload = UTF-8 command
 *
 * CTRL commands:
 *   TOUCH|DOWN|x|y / TOUCH|MOVE|x|y / TOUCH|UP|x|y  (x,y normalized 0..10000)
 *   KEY|BACK|DOWN / KEY|BACK|UP
 *   PING
 */
public class ReceiverActivity extends Activity {
    public static final int PORT = 5000;
    public static final int DISCOVERY_PORT = 5001;
    private static final String BEACON_PREFIX = "CARCAST|";
    private static final byte TYPE_VIDEO = 0x01;
    private static final byte TYPE_CTRL = 0x02;

    private ImageView frameView;
    private View statusPanel;
    private TextView statusText;
    private TextView ipText;
    private TextView connBadge;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private DatagramSocket beaconSocket;
    private volatile DataOutputStream ctrlOut;
    private int displayMode = 0; // 0=FIT,1=FILL,2=STRETCH

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_receiver);

        frameView = (ImageView) findViewById(R.id.frame);
        statusPanel = findViewById(R.id.status_panel);
        statusText = (TextView) findViewById(R.id.status);
        ipText = (TextView) findViewById(R.id.ip);
        connBadge = (TextView) findViewById(R.id.conn_badge);
        ipText.setText(getLocalIp() + ":" + PORT);

        frameView.setOnTouchListener((v, ev) -> {
            sendTouch(ev);
            return true;
        });

        final TextView modeBtn = (TextView) findViewById(R.id.mode_btn);
        View updateBtn = findViewById(R.id.update_btn);
        try { startService(new Intent(this, KeepAliveService.class)); } catch (Exception ignored) { }
        Updater.check(this, "receiver");
        modeBtn.setOnClickListener(v -> {
            displayMode = (displayMode + 1) % 3;
            if (displayMode == 0) { frameView.setScaleType(ImageView.ScaleType.FIT_CENTER); modeBtn.setText("适配:FIT"); }
            else if (displayMode == 1) { frameView.setScaleType(ImageView.ScaleType.CENTER_CROP); modeBtn.setText("适配:FILL"); }
            else { frameView.setScaleType(ImageView.ScaleType.FIT_XY); modeBtn.setText("适配:拉伸"); }
        });
        View.OnClickListener doUpdate = v -> { android.widget.Toast.makeText(this, "正在检查更新…", android.widget.Toast.LENGTH_SHORT).show(); Updater.check(this, "receiver", false); };
        if (updateBtn != null) updateBtn.setOnClickListener(doUpdate);
        modeBtn.setOnLongClickListener(v -> { doUpdate.onClick(v); return true; });
    }

    @Override
    public void onBackPressed() {
        // Forward BACK to phone when mirroring; long-press/real exit is via home.
        if (ctrlOut != null) {
            sendCtrl("KEY|BACK|DOWN");
            sendCtrl("KEY|BACK|UP");
        } else {
            super.onBackPressed();
        }
    }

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

    private void acceptLoop() {
        while (running) {
            try {
                serverSocket = new ServerSocket(PORT);
                serverSocket.setReuseAddress(true);
                serverSocket.setReceiveBufferSize(256 * 1024);
                while (running) {
                    showStatus("等待手机连接…", true, false);
                    Socket client = serverSocket.accept();
                    showStatus("已连接: " + client.getInetAddress().getHostAddress(), false, true);
                    handleClient(client);
                }
            } catch (IOException e) {
                if (running) showStatus("监听中断，正在重试…", true, false);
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
                        statusPanel.setVisibility(View.GONE);
                        ImageView v = frameView;
                        Bitmap old = (v.getDrawable() instanceof BitmapDrawable)
                                ? ((BitmapDrawable) v.getDrawable()).getBitmap() : null;
                        v.setImageBitmap(bmp);
                        if (old != null && old != bmp) old.recycle();
                    });
                } else {
                    // Unknown/control payload from sender (e.g. PONG): skip.
                    skipFully(in, len);
                }
            }
        } catch (IOException ignored) {
            // disconnect: fall back to accept loop
        } finally {
            ctrlOut = null;
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            try { if (out != null) out.close(); } catch (IOException ignored) { }
            try { client.close(); } catch (IOException ignored) { }
        }
    }

    private static void skipFully(DataInputStream in, int len) throws IOException {
        int left = len;
        while (left > 0) {
            int n = (int) in.skip(left);
            if (n <= 0) { in.readByte(); n = 1; }
            left -= n;
        }
    }

    private void sendTouch(MotionEvent ev) {
        if (ctrlOut == null) return;
        int action = ev.getActionMasked();
        String name;
        if (action == MotionEvent.ACTION_DOWN) name = "DOWN";
        else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) name = "UP";
        else return; // MOVE skipped: sender dispatches on UP; avoids UI-thread flood
        int[] pt = mapToImage(ev.getX(), ev.getY());
        if (pt == null) return;
        sendCtrl("TOUCH|" + name + "|" + pt[0] + "|" + pt[1]);
    }

    /** Map view coords to normalized 0..10000 image coords, or null if outside image. */
    private int[] mapToImage(float x, float y) {
        if (!(frameView.getDrawable() instanceof BitmapDrawable)) return null;
        Bitmap bmp = ((BitmapDrawable) frameView.getDrawable()).getBitmap();
        if (bmp == null) return null;
        Matrix m = frameView.getImageMatrix();
        float[] vals = new float[9];
        m.getValues(vals);
        float scale = vals[Matrix.MSCALE_X];
        float dx = vals[Matrix.MTRANS_X];
        float dy = vals[Matrix.MTRANS_Y];
        float imgW = bmp.getWidth() * scale;
        float imgH = bmp.getHeight() * scale;
        if (x < dx || x > dx + imgW || y < dy || y > dy + imgH) return null;
        int nx = (int) ((x - dx) / imgW * 10000);
        int ny = (int) ((y - dy) / imgH * 10000);
        nx = Math.max(0, Math.min(10000, nx));
        ny = Math.max(0, Math.min(10000, ny));
        return new int[] { nx, ny };
    }

    private void sendCtrl(final String cmd) {
        final DataOutputStream out = ctrlOut;
        if (out == null) return;
        // ponytail: network off UI thread; ceiling = per-tap thread, fine for DOWN/UP only; upgrade path = single sender looper.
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

    private void showStatus(final String msg, final boolean showPanel, final boolean connected) {
        runOnUiThread(() -> {
            statusText.setText(msg);
            statusPanel.setVisibility(showPanel ? View.VISIBLE : View.GONE);
            if (connBadge != null) {
                connBadge.setText(connected ? "● 已连接" : "● 待连接");
                connBadge.setTextColor(connected ? 0xFF7CF5A5 : 0xFF9AA7B4);
            }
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
            if (wm != null) return Formatter.formatIpAddress(wm.getConnectionInfo().getIpAddress());
        } catch (Exception ignored) { }
        return "0.0.0.0";
    }
}
