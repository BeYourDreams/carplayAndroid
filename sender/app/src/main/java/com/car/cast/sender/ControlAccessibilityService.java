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

    // ponytail: normalized coords 0..1; used for NAV zoom gestures; ceiling = single swipe, no pinch; upgrade path = two-finger GestureDescription.
    void injectSwipe(float nx1, float ny1, float nx2, float ny2, long durationMs) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Path path = new Path();
        path.moveTo(nx1 * dm.widthPixels, ny1 * dm.heightPixels);
        path.lineTo(nx2 * dm.widthPixels, ny2 * dm.heightPixels);
        dispatch(path, Math.max(80, Math.min(800, durationMs)));
    }

    // ponytail: two-finger pinch for map zoom; ceiling = fixed center/radius, works on most map apps; upgrade path = app-specific nav SDK.
    void injectPinch(float cx, float cy, float startDy, float endDy, long durationMs) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float x = cx * dm.widthPixels;
        float y = cy * dm.heightPixels;
        float s = startDy * dm.heightPixels;
        float e = endDy * dm.heightPixels;
        Path p1 = new Path(); p1.moveTo(x, y - s); p1.lineTo(x, y - e);
        Path p2 = new Path(); p2.moveTo(x, y + s); p2.lineTo(x, y + e);
        long dur = Math.max(120, Math.min(800, durationMs));
        GestureDescription.StrokeDescription s1 = new GestureDescription.StrokeDescription(p1, 0, dur);
        GestureDescription.StrokeDescription s2 = new GestureDescription.StrokeDescription(p2, 0, dur);
        GestureDescription gd = new GestureDescription.Builder().addStroke(s1).addStroke(s2).build();
        dispatchGesture(gd, null, null);
    }

    // --- VirtualDisplay touch queue (API 30+) ---
    // ponytail: DOWN/MOVE/UP coalesced into one gesture per interaction (tap or swipe); ceiling = no real-time finger tracking / no multi-touch, but supports map pan; upgrade path = StrokeDescription.willContinue segments with dispatch callback.
    private static final class VdTouch {
        int displayId = -1;
        boolean down;
        float sx, sy, px, py; // start point, latest pending move point
        boolean hasPendingMove;
    }
    private final VdTouch vdTouch = new VdTouch();

    public void injectTouchOnDisplay(String action, float nx, float ny, int displayId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        android.view.Display display = getSystemService(android.hardware.display.DisplayManager.class).getDisplay(displayId);
        if (display == null) return;
        android.graphics.Point size = new android.graphics.Point();
        display.getRealSize(size);
        float x = clamp01(nx) * Math.max(1, size.x - 1);
        float y = clamp01(ny) * Math.max(1, size.y - 1);
        synchronized (vdTouch) {
            if ("DOWN".equals(action)) {
                // Cancel stale gesture state (missed UP).
                vdTouch.displayId = displayId;
                vdTouch.down = true;
                vdTouch.sx = vdTouch.px = x;
                vdTouch.sy = vdTouch.py = y;
                vdTouch.hasPendingMove = false;
                return;
            }
            if ("MOVE".equals(action)) {
                if (!vdTouch.down || vdTouch.displayId != displayId) return;
                vdTouch.px = x; vdTouch.py = y;
                vdTouch.hasPendingMove = true;
                return;
            }
            if ("UP".equals(action)) {
                if (!vdTouch.down || vdTouch.displayId != displayId) {
                    // stray UP: tap at point
                    dispatchVdTap(displayId, x, y);
                    return;
                }
                float ex = vdTouch.hasPendingMove ? vdTouch.px : x;
                float ey = vdTouch.hasPendingMove ? vdTouch.py : y;
                float sx = vdTouch.sx, sy = vdTouch.sy;
                vdTouch.down = false;
                vdTouch.hasPendingMove = false;
                dispatchVdTapOrSwipe(displayId, sx, sy, ex, ey);
            }
        }
    }

    private void dispatchVdTap(int displayId, float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 1, y + 1);
        dispatchOnDisplay(p, 50, displayId);
    }

    private void dispatchVdTapOrSwipe(int displayId, float sx, float sy, float ex, float ey) {
        float dx = ex - sx, dy = ey - sy;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);
        Path p = new Path();
        p.moveTo(sx, sy);
        if (dist < 20f) {
            p.lineTo(sx + 1, sy + 1);
            dispatchOnDisplay(p, 50, displayId);
        } else {
            p.lineTo(ex, ey);
            long dur = Math.max(80, Math.min(600, (long) (dist * 0.7f)));
            dispatchOnDisplay(p, dur, displayId);
        }
    }

    private void dispatchOnDisplay(Path path, long duration, int displayId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).setDisplayId(displayId).build();
        dispatchGesture(gd, null, null);
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }
}
