package com.car.cast.sender;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1001;

    private EditText ipInput;
    private EditText qualityInput;
    private TextView status;
    private int pendingQuality = 60;
    private String pendingHost = "";
    private int pendingPort = 5000;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ipInput = (EditText) findViewById(R.id.ip_input);
        qualityInput = (EditText) findViewById(R.id.quality_input);
        status = (TextView) findViewById(R.id.status);
        Button startBtn = (Button) findViewById(R.id.start_btn);
        Button stopBtn = (Button) findViewById(R.id.stop_btn);

        startBtn.setOnClickListener(v -> requestCapture());
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CaptureService.class));
            status.setText("已停止");
        });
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
            status.setText("请输入车机 IP");
            return;
        }
        int quality = 60;
        try { quality = Math.max(10, Math.min(100, Integer.parseInt(qualityInput.getText().toString().trim()))); }
        catch (NumberFormatException ignored) { }

        pendingHost = host;
        pendingPort = port;
        pendingQuality = quality;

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
        startService(svc); // minSdk 21; foreground promotion happens inside service
        status.setText("投屏中 -> " + pendingHost + ":" + pendingPort);
    }
}
