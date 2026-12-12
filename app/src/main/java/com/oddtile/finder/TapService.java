package com.oddtile.finder;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;
import java.util.concurrent.atomic.AtomicInteger;

public class TapService extends AccessibilityService {
    static volatile TapService instance;
    // Shown in the panel's status line
    static final AtomicInteger sent = new AtomicInteger(), ok = new AtomicInteger(), bad = new AtomicInteger();

    private static final AccessibilityService.GestureResultCallback RESULT =
            new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gesture) { ok.incrementAndGet(); }
                @Override public void onCancelled(GestureDescription gesture) { bad.incrementAndGet(); }
            };

    @Override protected void onServiceConnected() { instance = this; }

    @Override public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override public void onInterrupt() { }

    // Presses for about as long as a real finger tap
    void tap(float x, float y) {
        sent.incrementAndGet();
        try {
            Path path = new Path();
            path.moveTo(x, y);
            long hold = 55 + (long) (Math.random() * 20);
            if (!dispatchGesture(new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, hold)).build(), RESULT, null))
                bad.incrementAndGet();
        } catch (RuntimeException e) {
            bad.incrementAndGet();
        }
    }
}
