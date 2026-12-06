package com.car.cast.sender;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1001;
    private static final int DISCOVERY_PORT = 5001;
    private static final String BEACON_PREFIX = "CARCAST|";

    private EditText ipInput;
    private EditText qualityInput;
    private EditText maxSizeInput;
    private TextView status;
    private TextView discoverStatus;
    private final ArrayList<String> deviceItems = new ArrayList<String>();
    private final LinkedHashMap<String, String> deviceAddrs = new LinkedHashMap<String, String>(); // label -> ip:port
    private ArrayAdapter<String> adapter;
    private volatile boolean discovering;
    private DatagramSocket discoverySocket;

    private int pendingQuality = 55;
    private int pendingMaxSize = 960;
    private String pendingHost = "";
    private int pendingPort = 5000;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ipInput = (EditText) findViewById(R.id.ip_input);
        qualityInput = (EditText) findViewById(R.id.quality_input);
        maxSizeInput = (EditText) findViewById(R.id.maxsize_input);
        status = (TextView) findViewById(R.id.status);
        discoverStatus = (TextView) findViewById(R.id.discover_status);
        ListView list = (ListView) findViewById(R.id.device_list);
        Button startBtn = (Button) findViewById(R.id.start_btn);
        Button stopBtn = (Button) findViewById(R.id.stop_btn);

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, deviceItems);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            String label = deviceItems.get(pos);
            String addr = deviceAddrs.get(label);
            if (addr != null) {
                ipInput.setText(addr);
                status.setText("已选择: " + label);
            }
        });

        startBtn.setOnClickListener(v -> requestCapture());
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CaptureService.class));
            status.setText("已停止");
        });

        Button updateBtn = (Button) findViewById(R.id.update_btn);
        updateBtn.setOnClickListener(v -> { android.widget.Toast.makeText(this, "正在检查更新…", android.widget.Toast.LENGTH_SHORT).show(); Updater.check(this, "sender", false); });
        Updater.check(this, "sender");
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
        if (host.isEmpty()) {
            status.setText("请先选择或输入车机地址");
            return;
        }
        int quality = 55;
        try { quality = Math.max(10, Math.min(100, Integer.parseInt(qualityInput.getText().toString().trim()))); }
        catch (NumberFormatException ignored) { }
        int maxSize = 960;
        try { maxSize = Math.max(480, Math.min(1920, Integer.parseInt(maxSizeInput.getText().toString().trim()))); }
        catch (NumberFormatException ignored) { }

        pendingHost = host;
        pendingPort = port;
        pendingQuality = quality;
        pendingMaxSize = maxSize;

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        status.setText("请求录屏权限…");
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
        status.setText("投屏中 -> " + pendingHost + ":" + pendingPort + " (q=" + pendingQuality + ", max=" + pendingMaxSize + ")");
    }
}
