package com.rabbit.sleepguard;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.Toast;

/** One consent, one display. No image surface between requests and no persisted grant. */
public final class ProjectionService extends Service {
    private static final String STOP = "com.rabbit.sleepguard.STOP_PROJECTION";
    private static final int NOTE = 2112;
    private static volatile ProjectionService active;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private ScreenShareController controller;
    private boolean registered;
    private int width, height;
    private FrameCallback pending;
    /** True when frames come from silent capture (Operit Access primary, Shizuku backup): no MediaProjection, no end on screen off. */
    private boolean shell;
    private final KeepAliveHelper keepAlive = new KeepAliveHelper();
    private volatile String lastSource = "";
    private final Runnable timeout = () -> finishFrame(null, shell
            ? (preferAccess(this) ? "access_frame_timeout" : "shizuku_frame_timeout")
            : "projection_frame_timeout");
    private final BroadcastReceiver off = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!shell) { end(); return; }
            boolean screenOff = Intent.ACTION_SCREEN_OFF.equals(intent.getAction());
            keepAlive.syncInteractive(ProjectionService.this, !screenOff);
            if (controller != null) controller.screenChanged(screenOff);
        }
    };
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() { end(); }
        @Override public void onCapturedContentResize(int w, int h) {
            if (active != ProjectionService.this || w <= 0 || h <= 0) return;
            int longest = Math.max(w, h);
            int nextWidth = ProjectionFrame.dimension(w, longest);
            int nextHeight = ProjectionFrame.dimension(h, longest);
            if (width == nextWidth && height == nextHeight) return;
            try {
                clearReader();
                width = nextWidth;
                height = nextHeight;
                display.resize(width, height, getResources().getConfiguration().densityDpi);
                if (pending != null) attachReader();
            } catch (RuntimeException e) { end(); }
        }
    };

    interface FrameCallback { void complete(Bitmap frame, String error); }

    static boolean running() { return active != null; }
    static boolean shellMode() { ProjectionService s = active; return s != null && s.shell; }
    static boolean canSilentShare(Context context) {
        return Build.VERSION.SDK_INT >= 30 && (OperitLink.canScreenshot(context) || ShizukuShell.granted());
    }
    static boolean preferAccess(Context context) {
        return OperitLink.canScreenshot(context) && !OperitLink.knownAccessibilityOff();
    }
    static String channelLabel(Context context) {
        if (!shellMode()) return "系统授权";
        boolean access = preferAccess(context);
        boolean shizuku = ShizukuShell.granted();
        if (access && shizuku) return "Access 主力 · Shizuku 备份";
        if (access) return "Access 常驻";
        if (shizuku) return "Shizuku 备份";
        return "Access / Shizuku";
    }
    static String detail() {
        ProjectionService s = active;
        if (s == null || s.controller == null) return "";
        String base = s.controller.detail();
        String src = s.lastSource;
        return src.isEmpty() ? base : base + " · 通道：" + src;
    }
    static void stop() { if (active != null) active.end(); }

    static void start(Context context, Intent grant) {
        context.startForegroundService(new Intent(context, ProjectionService.class)
                .putExtra("grant", grant));
    }

    /** Starts silent sharing (Operit Access primary, Shizuku backup) without a MediaProjection prompt. */
    static void startShell(Context context) {
        context.startForegroundService(new Intent(context, ProjectionService.class)
                .putExtra("shell", true));
    }

    /** Brings silent sharing back after the process was killed, if she never turned it off. */
    static void resume(Context context) {
        try {
            GuardPreferences prefs = new GuardPreferences(context);
            if (Build.VERSION.SDK_INT >= 30 && !running() && prefs.shellSharing()
                    && prefs.configured() && canSilentShare(context)) startShell(context);
        } catch (RuntimeException ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            end();
            return START_NOT_STICKY;
        }
        if (running()) {
            if (shell) keepAlive.syncInteractive(this);
            return shell ? START_STICKY : START_NOT_STICKY;
        }
        try {
            GuardPreferences prefs = new GuardPreferences(this);
            Intent grant = intent == null ? null : intent.getParcelableExtra("grant");
            shell = grant == null && ((intent != null && intent.getBooleanExtra("shell", false))
                    || (intent == null && prefs.shellSharing()));
            if (Build.VERSION.SDK_INT < 30 || (grant == null && !shell) || !prefs.configured()
                    || (shell && !canSilentShare(this))) {
                end();
                return START_NOT_STICKY;
            }
            PendingIntent stop = PendingIntent.getService(this, NOTE,
                    new Intent(this, ProjectionService.class).setAction(STOP),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            if (shell) {
                boolean accessPrimary = preferAccess(this);
                GuardNotification.foreground(this, NOTE,
                        accessPrimary ? "屏幕共享中（Access 常驻）" : "屏幕共享中（Shizuku 备份）",
                        "伴侣可按需看屏幕（Access 优先，Shizuku 自动备份）；锁屏暂停，解锁恢复",
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, stop);
                active = this;
                lastSource = accessPrimary ? "Access 待命" : "Shizuku 备份待命";
                prefs.setScreenSharing(false); // The legacy control path must not inherit this grant.
                prefs.setShellSharing(true);
                if (ShizukuShell.granted()) {
                    ShizukuShell.connect(this);
                    KeepAliveHelper.applyShizukuExemptions(this);
                }
                keepAlive.syncInteractive(this);
                IntentFilter changes = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                changes.addAction(Intent.ACTION_SCREEN_ON);
                changes.addAction(Intent.ACTION_USER_PRESENT);
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(off, changes, Context.RECEIVER_NOT_EXPORTED);
                else registerReceiver(off, changes);
                registered = true;
                controller = new ScreenShareController(this, prefs);
                return START_STICKY;
            }
            GuardNotification.foreground(this, NOTE, "系统屏幕共享中",
                    "伴侣可按需看屏幕；可用 Operit 插件帮你点 · 熄屏结束", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, stop);
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(Activity.RESULT_OK, grant);
            projection.registerCallback(callback, main);
            Rect bounds = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
            int longest = Math.max(bounds.width(), bounds.height());
            width = ProjectionFrame.dimension(bounds.width(), longest);
            height = ProjectionFrame.dimension(bounds.height(), longest);
            display = projection.createVirtualDisplay("RabbitShare", width, height,
                    getResources().getConfiguration().densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    null, null, main);
            if (display == null) throw new IllegalStateException("Display unavailable");
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(off, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(off, filter);
            registered = true;
            active = this;
            prefs.setScreenSharing(false); // The legacy control path must not inherit this grant.
            ShizukuShell.connect(this);
            controller = new ScreenShareController(this, prefs);
        } catch (RuntimeException e) {
            Toast.makeText(this, "系统共享未能启动，请重新授权", Toast.LENGTH_LONG).show();
            end();
        }
        return START_NOT_STICKY;
    }

    void capture(FrameCallback done) {
        if (active != this || pending != null) { done.complete(null, active != this ? "share_stopped" : "capture_busy"); return; }
        if (shell) {
            pending = done;
            main.postDelayed(timeout, 7500);
            if (OperitLink.canScreenshot(this)) {
                OperitLink.screenshot(this, (frame, accessError) -> main.post(() -> {
                    if (pending != done) {
                        if (frame != null) frame.recycle();
                        return;
                    }
                    if (frame != null) {
                        lastSource = "Access";
                        finishFrame(frame, null);
                        return;
                    }
                    if (ShizukuShell.granted()) {
                        captureViaShizuku(done, accessError);
                    } else {
                        lastSource = "Access 未取到帧";
                        finishFrame(null, accessError != null ? accessError : "access_capture_failed");
                    }
                }));
                return;
            }
            if (ShizukuShell.granted()) {
                captureViaShizuku(done, null);
                return;
            }
            finishFrame(null, OperitLink.installed(this) ? "access_storage_permission_required" : "silent_capture_unavailable");
            return;
        }
        pending = done;
        main.postDelayed(timeout, 4500);
        try { attachReader(); }
        catch (RuntimeException e) { finishFrame(null, "projection_attach_failed"); }
    }

    private void captureViaShizuku(FrameCallback done, String primaryError) {
        ShizukuShell.screenshot(this, (frame, error) -> main.post(() -> {
            if (pending != done) {
                if (frame != null) frame.recycle();
                return;
            }
            if (frame != null) {
                lastSource = "Shizuku 备份";
                finishFrame(frame, null);
            } else {
                lastSource = primaryError != null ? "主备均未取到帧" : "Shizuku 备份未取到帧";
                String combined = primaryError != null ? primaryError + "__backup_" + error : error;
                finishFrame(null, combined);
            }
        }));
    }

    private void attachReader() {
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(source -> {
            if (reader != source || pending == null) return;
            Bitmap bitmap = null;
            try (Image image = source.acquireLatestImage()) {
                if (image == null) return;
                Image.Plane plane = image.getPlanes()[0];
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                bitmap.copyPixelsFromBuffer(ProjectionFrame.pixels(plane.getBuffer(), width, height,
                        plane.getPixelStride(), plane.getRowStride()));
            } catch (RuntimeException e) {
                if (bitmap != null) bitmap.recycle();
                bitmap = null;
            }
            finishFrame(bitmap, bitmap == null ? "projection_frame_unavailable" : null);
        }, main);
        display.setSurface(reader.getSurface());
    }

    private void finishFrame(Bitmap frame, String error) {
        FrameCallback done = pending;
        pending = null;
        main.removeCallbacks(timeout);
        clearReader();
        if (done != null) done.complete(frame, error);
        else if (frame != null) frame.recycle();
    }

    private void clearReader() {
        if (reader == null) return;
        try { display.setSurface(null); } catch (RuntimeException ignored) {}
        reader.close();
        reader = null;
    }

    private void end() {
        if (shell) new GuardPreferences(this).setShellSharing(false);
        release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    void keepAliveTick(boolean interactive) {
        if (shell && active == this) keepAlive.syncInteractive(this, interactive);
    }

    private void release() {
        if (active == this) active = null;
        keepAlive.releaseAll();
        if (controller != null) { controller.close(); controller = null; }
        main.removeCallbacksAndMessages(null);
        pending = null;
        clearReader();
        if (display != null) { display.release(); display = null; }
        if (projection != null) {
            projection.unregisterCallback(callback);
            try { projection.stop(); } catch (RuntimeException ignored) {}
            projection = null;
        }
        if (registered) { unregisterReceiver(off); registered = false; }
    }

    @Override public void onDestroy() { release(); super.onDestroy(); }
    @Override public IBinder onBind(Intent intent) { return null; }
}
