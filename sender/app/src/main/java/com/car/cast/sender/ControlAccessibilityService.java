package com.car.cast.sender;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

/**
 * Optional: enable in system Accessibility settings to allow car-side touch/key control.
 * Without this service, mirroring still works (view-only).
 */
public class ControlAccessibilityService extends AccessibilityService {
    static volatile ControlAccessibilityService instance;

    private float downX;
    private float downY;
    private float lastX;
    private float lastY;
    private boolean hasDown;

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    void injectKey(String key, String action) {
        if (!"DOWN".equals(action)) return; // perform once on DOWN
        if ("BACK".equals(key)) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        } else if ("HOME".equals(key)) {
            performGlobalAction(GLOBAL_ACTION_HOME);
        } else if ("RECENTS".equals(key)) {
            performGlobalAction(GLOBAL_ACTION_RECENTS);
        }
    }

    void injectTouch(String action, float nx, float ny) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return; // dispatchGesture needs API 24
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float x = nx * dm.widthPixels;
        float y = ny * dm.heightPixels;
        if ("DOWN".equals(action)) {
            downX = x; downY = y; lastX = x; lastY = y; hasDown = true;
            return;
        }
        if ("MOVE".equals(action)) {
            if (hasDown) { lastX = x; lastY = y; }
            return;
        }
        if ("UP".equals(action)) {
            if (!hasDown) { downX = x; downY = y; }
            float sx = hasDown ? downX : x;
            float sy = hasDown ? downY : y;
            hasDown = false;
            dispatchTapOrSwipe(sx, sy, x, y);
        }
    }

    private void dispatchTapOrSwipe(float sx, float sy, float ex, float ey) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        float dx = ex - sx;
        float dy = ey - sy;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);
        Path path = new Path();
        path.moveTo(sx, sy);
        if (dist < 20) {
            // Tap: tiny move so gesture is valid.
            path.lineTo(sx + 1, sy + 1);
            dispatch(path, 50);
        } else {
            path.lineTo(ex, ey);
            // Duration scales with distance; capped for responsiveness.
            long dur = Math.max(80, Math.min(500, (long) (dist * 0.8f)));
            dispatch(path, dur);
        }
    }

    private void dispatch(Path path, long duration) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
        dispatchGesture(gd, null, null);
    }

    // ponytail: API 30+ can target a virtual display; ceiling = tap on UP only (caller sends DOWN+UP), no drag; upgrade path = per-display stroke state.
    public void injectTouchOnDisplay(String action, float nx, float ny, int displayId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !"UP".equals(action)) return;
        android.view.Display display = getSystemService(android.hardware.display.DisplayManager.class).getDisplay(displayId);
        if (display == null) return;
        android.graphics.Point size = new android.graphics.Point();
        display.getRealSize(size);
        float x = Math.max(0f, Math.min(1f, nx)) * Math.max(1, size.x - 1);
        float y = Math.max(0f, Math.min(1f, ny)) * Math.max(1, size.y - 1);
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 1, y + 1); // tap: gesture needs a non-empty path
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0, 50);
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).setDisplayId(displayId).build();
        dispatchGesture(gd, null, null);
    }
}
