package com.oddtile.finder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

public class CaptureService extends Service {
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private Marker marker;
    private LinearLayout panel;
    private LinearLayout stopBox;
    private TextView status;
    private SharedPreferences prefs;
    private volatile Detector.Result current;
    private Detector.Result tapped;
    private final Random rnd = new Random();
    private int tries, lastSig, width, height;
    private Image held;
    private boolean queued;
    private long lastRun, lastTap;
    private volatile boolean stopped; // set the moment STOP is pressed: nothing scans or taps after that

    // Taps once the detection has held still for the chosen delay; retries only while nothing changes
    private final Runnable tapNow = new Runnable() {
        @Override public void run() {
            Detector.Result r = current;
            if (stopped || r == null || TapService.instance == null || !prefs.getBoolean("auto", true)) return;
            long wait = lastTap + 90 - SystemClock.uptimeMillis();
            if (wait > 0) { bg.postDelayed(this, wait); return; }
            if (sameLevel(r, tapped)) { if (++tries > 3) return; }
            else { tapped = r; tries = 1; }
            tapOdd(r);
            bg.postDelayed(this, 800);
        }
    };

    // Scan thread: newest frame only, at most every 40 ms, and only if the screen changed
    private final Runnable process = new Runnable() {
        @Override public void run() {
            queued = false;
            Image image = held;
            held = null;
            if (image == null) return;
            if (stopped) { image.close(); return; }
            lastRun = SystemClock.uptimeMillis();
            try {
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
                int rs = plane.getRowStride(), ps = plane.getPixelStride();
                int sig = 17;
                for (int py = 0; py < height; py += height / 64)
                    for (int px = 0; px < width; px += width / 32)
                        sig = sig * 31 + buf.getInt(py * rs + px * ps);
                if (sig == lastSig) return;
                handle(Detector.find((x, y) -> {
                    int v = buf.getInt(y * rs + x * ps);
                    return (v & 255) << 16 | (v & 0xFF00) | (v >> 16 & 255);
                }, width, height));
                lastSig = sig;
            } catch (RuntimeException ignored) {
                // skip this frame
            } finally {
                image.close();
            }
        }
    };

    // Main thread: keeps the status line current
    private final Runnable statusTick = new Runnable() {
        @Override public void run() {
            boolean on = TapService.instance != null;
            Detector.Result r = current;
            String s = (on ? "Tapper on" : "TAPPER OFF: enable it in Accessibility")
                    + " | " + (r == null ? "no grid" : "R" + r.row + "C" + r.col)
                    + " | taps " + TapService.sent + ", ok " + TapService.ok + ", bad " + TapService.bad;
            if (!s.contentEquals(status.getText())) {
                status.setText(s);
                status.setTextColor(on ? 0xFFCCCCCC : 0xFFFF6B6B);
            }
            status.postDelayed(this, 400);
        }
    };

    private int delay() { return 30 + (100 - prefs.getInt("speed", 90)) * 5; }

    private static boolean near(int a, int b, int tol) {
        return Math.abs((a >> 16 & 255) - (b >> 16 & 255)) <= tol
                && Math.abs((a >> 8 & 255) - (b >> 8 & 255)) <= tol
                && Math.abs((a & 255) - (b & 255)) <= tol;
    }

    // Same odd tile and colours, ignoring tiny frame-to-frame variation
    private static boolean sameSpot(Detector.Result a, Detector.Result b) {
        return a.left == b.left && a.top == b.top && a.size == b.size
                && near(a.baseRgb, b.baseRgb, 4) && near(a.oddRgb, b.oddRgb, 4);
    }

    // Same level as the one already tapped (same grid, same base colour)
    private static boolean sameLevel(Detector.Result a, Detector.Result t) {
        return t != null && a.left == t.left && a.top == t.top && a.size == t.size && near(a.baseRgb, t.baseRgb, 10);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int id) {
        if (in != null && "STOP".equals(in.getAction())) {
            stopScanning();
            return START_NOT_STICKY;
        }
        if (in == null || projection != null) return START_NOT_STICKY;
        prefs = getSharedPreferences("s", MODE_PRIVATE);
        TapService.sent.set(0);
        TapService.ok.set(0);
        TapService.bad.set(0);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("c", "Capture", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, CaptureService.class).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE);
        Notification note = new Notification.Builder(this, "c")
                .setContentTitle("Odd Tile Finder is running")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, note);

        WindowManager wm = getSystemService(WindowManager.class);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        final int w = dm.widthPixels, h = dm.heightPixels;
        width = w;
        height = h;

        marker = new Marker(this);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.alpha = 0.7f; // Android 12+ blocks touches under overlays more opaque than 0.8
        if (Build.VERSION.SDK_INT >= 30)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        wm.addView(marker, lp);
        addPanel(wm, w, h);
        addStopButton(wm, w, h);

        thread = new HandlerThread("scan");
        thread.start();
        bg = new Handler(thread.getLooper());
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::onFrame, bg);
        projection = getSystemService(MediaProjectionManager.class)
                .getMediaProjection(in.getIntExtra("code", 0), in.getParcelableExtra("data"));
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, new Handler(Looper.getMainLooper()));
        display = projection.createVirtualDisplay("scan", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        if (TapService.instance == null)
            Toast.makeText(this, "To allow tapping: Settings > Accessibility > Odd Tile Finder tapper",
                    Toast.LENGTH_LONG).show();
        return START_NOT_STICKY;
    }

    // Keeps only the newest frame and schedules one scan
    private void onFrame(ImageReader r) {
        if (stopped) return;
        try {
            Image image = r.acquireLatestImage();
            if (image == null) return;
            if (held != null) held.close();
            held = image;
            if (!queued) {
                queued = true;
                bg.postDelayed(process, Math.max(0, lastRun + 40 - SystemClock.uptimeMillis()));
            }
        } catch (RuntimeException ignored) {
            // skip this frame
        }
    }

    private void handle(Detector.Result res) {
        if (stopped) return;
        Detector.Result old = current;
        if (res == null ? old == null : old != null && sameSpot(res, old)) return;
        current = res;
        marker.post(() -> { marker.result = res; marker.invalidate(); });
        if (res == null) bg.removeCallbacks(tapNow);
        else if (!sameLevel(res, tapped)) { // new level: wait for the chosen delay, then tap
            bg.removeCallbacks(tapNow);
            bg.postDelayed(tapNow, delay());
        }
    }

    // Taps a random spot near the middle of the odd tile
    private void tapOdd(Detector.Result r) {
        TapService tapper = TapService.instance;
        if (stopped || r == null || tapper == null) return;
        lastTap = SystemClock.uptimeMillis();
        tapper.tap(r.left + r.size * (0.5f + (rnd.nextFloat() - 0.5f) * 0.3f),
                r.top + r.size * (0.5f + (rnd.nextFloat() - 0.5f) * 0.3f));
    }

    private TextView label(String text, int pad) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setPadding(pad, pad, pad, pad);
        return t;
    }

    // Floating controls: STOP, tap on/off, speed slider, delay label (drag it to move the panel), status line, TEST
    private void addPanel(WindowManager wm, int w, int h) {
        int pad = w / 54;
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(pad, pad, pad, pad);
        GradientDrawable back = new GradientDrawable();
        back.setColor(0xE6202020);
        back.setCornerRadius(pad * 2);
        panel.setBackground(back);

        TextView stopBtn = label("STOP", pad);
        stopBtn.setTextColor(0xFFFF6B6B);
        stopBtn.setTypeface(null, Typeface.BOLD);
        stopBtn.setPadding(pad * 2, pad, pad * 2, pad);
        stopBtn.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) stopScanning(); // on touch-down, so a cancelled touch can't stop it working
            return true;
        });
        TextView toggle = label(prefs.getBoolean("auto", true) ? "Tap ON" : "Tap OFF", pad);
        toggle.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                boolean on = !prefs.getBoolean("auto", true);
                prefs.edit().putBoolean("auto", on).apply();
                toggle.setText(on ? "Tap ON" : "Tap OFF");
                bg.removeCallbacks(tapNow);
                if (on) bg.postDelayed(tapNow, delay());
            }
            return true;
        });
        TextView ms = label(delay() + " ms", pad);
        SeekBar bar = new SeekBar(this);
        bar.setMax(100);
        bar.setProgress(prefs.getInt("speed", 90));
        bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        bar.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int value, boolean user) {
                prefs.edit().putInt("speed", value).apply();
                ms.setText(delay() + " ms");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(stopBtn);
        row.addView(toggle);
        row.addView(bar, new LinearLayout.LayoutParams(w * 32 / 100, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(ms);

        status = label("Starting...", pad / 2);
        status.setTextSize(12);
        TextView testBtn = label("TEST", pad);
        testBtn.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) bg.post(() -> tapOdd(current)); // one tap on the highlighted tile
            return true;
        });
        LinearLayout row2 = new LinearLayout(this);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.addView(status, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(testBtn);
        panel.addView(row);
        panel.addView(row2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = w * 17 / 100;
        lp.y = h * 115 / 1000;
        ms.setOnTouchListener(new View.OnTouchListener() {
            int x0, y0;
            float tx, ty;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    x0 = lp.x; y0 = lp.y; tx = e.getRawX(); ty = e.getRawY();
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    lp.x = x0 + (int) (e.getRawX() - tx);
                    lp.y = y0 + (int) (e.getRawY() - ty);
                    wm.updateViewLayout(panel, lp);
                }
                return true;
            }
        });
        wm.addView(panel, lp);
        status.post(statusTick);
    }

    // Stops everything at once: from this moment nothing scans or taps, even while the service is still shutting down
    private void stopScanning() {
        stopped = true;
        if (bg != null) bg.removeCallbacksAndMessages(null);
        stopSelf();
    }

    // Floating STOP button of its own, always on top: one touch stops the scanning.
    // The dotted grip on its left drags it out of the way; touching anywhere else on it stops.
    private void addStopButton(WindowManager wm, int w, int h) {
        float dp = getResources().getDisplayMetrics().density;
        int gap = Math.round(8 * dp);

        TextView stop = label("STOP", gap);
        stop.setTypeface(null, Typeface.BOLD);
        stop.setTextSize(16);
        stop.setPadding(gap, gap * 3 / 2, gap * 2, gap * 3 / 2);
        stop.setContentDescription("Stop scanning");
        stop.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) stopScanning(); // on touch-down, so a cancelled touch can't stop it working
            return true;
        });

        LinearLayout box = new LinearLayout(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable back = new GradientDrawable();
        back.setColor(0xF2D32F2F);
        back.setCornerRadius(Math.round(28 * dp));
        box.setBackground(back);
        Grip grip = new Grip(this);
        box.addView(grip, new LinearLayout.LayoutParams(Math.round(26 * dp), LinearLayout.LayoutParams.MATCH_PARENT));
        box.addView(stop);
        box.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        int bar = getResources().getIdentifier("status_bar_height", "dimen", "android");
        lp.x = Math.max(0, w - box.getMeasuredWidth() - gap * 2); // top-right corner, just under the status bar
        lp.y = (bar > 0 ? getResources().getDimensionPixelSize(bar) : 0) + gap;
        grip.setOnTouchListener(new View.OnTouchListener() {
            int x0, y0;
            float tx, ty;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    x0 = lp.x; y0 = lp.y; tx = e.getRawX(); ty = e.getRawY();
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    lp.x = Math.max(0, Math.min(w - box.getWidth(), x0 + (int) (e.getRawX() - tx))); // can't be dragged off screen
                    lp.y = Math.max(0, Math.min(h - box.getHeight(), y0 + (int) (e.getRawY() - ty)));
                    wm.updateViewLayout(box, lp);
                }
                return true;
            }
        });
        stopBox = box;
        wm.addView(box, lp);
    }

    @Override public void onDestroy() {
        stopped = true;
        if (bg != null) bg.removeCallbacksAndMessages(null);
        if (status != null) status.removeCallbacks(statusTick);
        if (display != null) display.release();
        if (thread != null) {
            thread.quitSafely();
            try { thread.join(); } catch (InterruptedException ignored) { }
        }
        if (held != null) held.close();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        WindowManager wm = getSystemService(WindowManager.class);
        if (marker != null) wm.removeView(marker);
        if (panel != null) wm.removeView(panel);
        if (stopBox != null) wm.removeView(stopBox);
        Toast.makeText(this, "Scanning stopped", Toast.LENGTH_SHORT).show();
        super.onDestroy();
    }

    // Draws only inside the gap around the tile and above the grid, so it never changes tile colours
    private static class Marker extends View {
        Detector.Result result;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] at = new int[2];

        Marker(Context context) {
            super(context);
            paint.setColor(Color.WHITE);
        }

        @Override protected void onDraw(Canvas canvas) {
            Detector.Result r = result;
            if (r == null) return;
            getLocationOnScreen(at);
            float x = r.left - at[0], y = r.top - at[1], e = r.gap * 0.55f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(r.gap * 0.6f);
            canvas.drawRect(x - e, y - e, x + r.size + e, y + r.size + e, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(getWidth() * 0.033f);
            canvas.drawText("Row " + r.row + ", col " + r.col + ": " + r.odd + " (others " + r.base + ")",
                    getWidth() * 0.08f, r.gridTop - at[1] - getWidth() * 0.045f, paint);
        }
    }

    // Two columns of three dots: marks the part of the stop button that drags it
    private static class Grip extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Grip(Context context) {
            super(context);
            paint.setColor(0xB3FFFFFF);
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float dx = getWidth() * 0.2f, dy = getWidth() * 0.28f, r = getWidth() * 0.075f;
            for (int i = -1; i <= 1; i++) {
                canvas.drawCircle(cx - dx, cy + i * dy, r, paint);
                canvas.drawCircle(cx + dx, cy + i * dy, r, paint);
            }
        }
    }
}
