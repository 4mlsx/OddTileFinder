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

public class CaptureService extends Service {
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private Marker marker;
    private LinearLayout panel;
    private SharedPreferences prefs;
    private Detector.Result current;
    private String last = "", tappedBase = "";
    private int tries, lastSig, width, height;
    private Image held;
    private boolean queued;
    private long lastRun;

    // Taps once the screen has held still for the chosen delay; retries only while nothing changes
    private final Runnable tapNow = new Runnable() {
        @Override public void run() {
            Detector.Result r = current;
            TapService tapper = TapService.instance;
            if (r == null || tapper == null || !prefs.getBoolean("auto", true)) return;
            if (r.base.equals(tappedBase)) { if (++tries > 3) return; }
            else { tappedBase = r.base; tries = 1; }
            tapper.tap(r.left + r.size / 2f, r.top + r.size / 2f);
            bg.postDelayed(this, 800);
        }
    };

    // Scan thread: looks at the newest frame at most every 40 ms, and only runs the full scan if the screen changed
    private final Runnable process = new Runnable() {
        @Override public void run() {
            queued = false;
            Image image = held;
            held = null;
            if (image == null) return;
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
                lastSig = sig;
                handle(Detector.find((x, y) -> {
                    int v = buf.getInt(y * rs + x * ps);
                    return (v & 255) << 16 | (v & 0xFF00) | (v >> 16 & 255);
                }, width, height));
            } catch (RuntimeException ignored) {
                // skip this frame
            } finally {
                image.close();
            }
        }
    };

    private int delay() { return 30 + (100 - prefs.getInt("speed", 90)) * 5; }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int id) {
        if (in != null && "STOP".equals(in.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (in == null || projection != null) return START_NOT_STICKY;
        prefs = getSharedPreferences("s", MODE_PRIVATE);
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
        lp.alpha = 0.79f; // Android 12+ blocks taps under a more opaque overlay
        if (Build.VERSION.SDK_INT >= 30)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        wm.addView(marker, lp);
        addPanel(wm, w, h);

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
        String key = res == null ? "" : res.left + "," + res.top + res.odd;
        if (key.equals(last)) return;
        last = key;
        current = res;
        marker.post(() -> { marker.result = res; marker.invalidate(); });
        if (res == null) bg.removeCallbacks(tapNow);
        else if (!res.base.equals(tappedBase)) { // new level: debounce, then tap
            bg.removeCallbacks(tapNow);
            bg.postDelayed(tapNow, delay());
        }
    }

    private TextView label(String text, int pad) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setPadding(pad, pad, pad, pad);
        return t;
    }

    // Floating controls: STOP, tap on/off, speed slider, delay label (drag it to move the panel)
    private void addPanel(WindowManager wm, int w, int h) {
        int pad = w / 54;
        panel = new LinearLayout(this);
        panel.setGravity(Gravity.CENTER_VERTICAL);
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
            if (e.getAction() == MotionEvent.ACTION_DOWN) stopSelf(); // on touch-down, so a cancelled touch can't stop it working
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
        panel.addView(stopBtn);
        panel.addView(toggle);
        panel.addView(bar, new LinearLayout.LayoutParams(w * 32 / 100, LinearLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(ms);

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
    }

    @Override public void onDestroy() {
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
        super.onDestroy();
    }

    // Draws only in the gaps and above the grid, so it never changes tile colours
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
            float x = r.left - at[0], y = r.top - at[1], e = r.size * 0.05f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(r.size * 0.06f);
            canvas.drawRect(x - e, y - e, x + r.size + e, y + r.size + e, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(getWidth() * 0.033f);
            canvas.drawText("Row " + r.row + ", col " + r.col + ": " + r.odd + " (others " + r.base + ")",
                    getWidth() * 0.08f, r.gridTop - at[1] - getWidth() * 0.045f, paint);
        }
    }
}
