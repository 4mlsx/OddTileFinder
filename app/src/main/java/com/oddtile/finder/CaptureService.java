package com.oddtile.finder;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowManager;
import java.nio.ByteBuffer;

public class CaptureService extends Service {
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Marker marker;
    private String last = "";

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int id) {
        if (in == null || projection != null) return START_NOT_STICKY;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("c", "Capture", NotificationManager.IMPORTANCE_LOW));
        Notification note = new Notification.Builder(this, "c")
                .setContentTitle("Odd Tile Finder is running")
                .setSmallIcon(android.R.drawable.ic_menu_view).build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, note);

        WindowManager wm = getSystemService(WindowManager.class);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        final int w = dm.widthPixels, h = dm.heightPixels;

        marker = new Marker(this);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.alpha = 0.8f; // Android 12+ blocks taps under a more opaque overlay
        if (Build.VERSION.SDK_INT >= 30)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        wm.addView(marker, lp);

        thread = new HandlerThread("scan");
        thread.start();
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> scan(r, w, h), new Handler(thread.getLooper()));
        projection = getSystemService(MediaProjectionManager.class)
                .getMediaProjection(in.getIntExtra("code", 0), in.getParcelableExtra("data"));
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, new Handler(Looper.getMainLooper()));
        display = projection.createVirtualDisplay("scan", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        return START_NOT_STICKY;
    }

    private void scan(ImageReader r, int w, int h) {
        try (Image image = r.acquireLatestImage()) {
            if (image == null) return;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
            Detector.Result res = Detector.find((x, y) -> {
                int i = y * rowStride + x * pixelStride;
                return (buf.get(i) & 255) << 16 | (buf.get(i + 1) & 255) << 8 | (buf.get(i + 2) & 255);
            }, w, h);
            String key = res == null ? "" : res.left + "," + res.top + res.odd;
            if (!key.equals(last)) {
                last = key;
                marker.post(() -> { marker.result = res; marker.invalidate(); });
            }
        }
    }

    @Override public void onDestroy() {
        if (display != null) display.release();
        if (thread != null) {
            thread.quitSafely();
            try { thread.join(); } catch (InterruptedException ignored) { }
        }
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (marker != null) getSystemService(WindowManager.class).removeView(marker);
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
