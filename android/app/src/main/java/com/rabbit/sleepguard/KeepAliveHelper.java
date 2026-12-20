package com.rabbit.sleepguard;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prevents OEM freezer / tombstone mechanisms (such as vivo OriginOS Hans) from suspending
 * silent screen-share heartbeats while the screen is interactive, and releases all locks
 * immediately when the screen turns off so standby battery is untouched.
 */
final class KeepAliveHelper {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean APPLYING = new AtomicBoolean();
    private static volatile long lastExemptedAt = 0L;
    private static volatile long lastOperitWakeAt = 0L;

    private PowerManager.WakeLock wakeLock;
    private long wakeAcquiredAt;
    private WifiManager.WifiLock wifiLock;
    private WindowManager anchorWindowManager;
    private View anchorView;

    static boolean ignoringBatteryOptimizations(Context context) {
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Idempotently whitelists Rabbit and Operit Access against Doze/background freezer via Shizuku. */
    static void applyShizukuExemptions(Context context) {
        if (context == null || !ShizukuShell.ready()) return;
        long now = SystemClock.elapsedRealtime();
        if (lastExemptedAt != 0L && now - lastExemptedAt < 5 * 60_000L) return;
        if (!APPLYING.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        StringBuilder cmd = new StringBuilder(512);
        appendPackageExemptions(cmd, app.getPackageName());
        if (OperitLink.installed(app)) {
            appendPackageExemptions(cmd, OperitLink.PACKAGE);
        }
        ShizukuShell.run(cmd.toString(), (ok, output) -> {
            if (ok) lastExemptedAt = SystemClock.elapsedRealtime();
            APPLYING.set(false);
        });
    }

    private static void appendPackageExemptions(StringBuilder cmd, String pkg) {
        String q = ShizukuShell.quote(pkg);
        cmd.append("cmd deviceidle whitelist +").append(q).append(" >/dev/null 2>&1 || true; ");
        cmd.append("appops set ").append(q).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; ");
        cmd.append("appops set ").append(q).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; ");
        cmd.append("appops set ").append(q).append(" WAKE_LOCK allow >/dev/null 2>&1 || true; ");
        cmd.append("appops set ").append(q).append(" SYSTEM_EXEMPT_FROM_HIBERNATION allow >/dev/null 2>&1 || true; ");
        cmd.append("cmd activity set-standby-bucket ").append(q).append(" active >/dev/null 2>&1 || true; ");
    }

    /** Gently wakes Operit's exported binder service in the background via Shizuku without opening any UI. */
    static void wakeOperitViaShizuku(Runnable onMainAfter) {
        if (!ShizukuShell.ready()) {
            MAIN.post(onMainAfter);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastOperitWakeAt != 0L && now - lastOperitWakeAt < 3_000L) {
            MAIN.post(onMainAfter);
            return;
        }
        lastOperitWakeAt = now;
        String cmd = "am startservice -n com.ai.assistance.operit.provider/.RemoteBinderService >/dev/null 2>&1"
                + " || cmd activity broadcast -p com.ai.assistance.operit.provider"
                + " -a com.ai.assistance.operit.provider.KEEP_ALIVE >/dev/null 2>&1 || true";
        ShizukuShell.run(cmd, (ok, out) -> MAIN.post(onMainAfter));
    }

    void syncInteractive(Context service) {
        boolean interactive = true;
        try {
            PowerManager pm = service.getSystemService(PowerManager.class);
            if (pm != null) interactive = pm.isInteractive();
        } catch (Throwable ignored) {}
        syncInteractive(service, interactive);
    }

    void syncInteractive(Context service, boolean interactive) {
        if (!interactive) {
            releaseLocks();
            detachAnchor();
            return;
        }
        acquireLocks(service);
        if (Settings.canDrawOverlays(service)) {
            attachAnchor(service);
        } else {
            detachAnchor();
        }
    }

    void releaseAll() {
        releaseLocks();
        detachAnchor();
    }

    private void acquireLocks(Context service) {
        try {
            PowerManager pm = service.getSystemService(PowerManager.class);
            if (pm != null) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rabbit:screen-share");
                    wakeLock.setReferenceCounted(false);
                }
                long now = SystemClock.elapsedRealtime();
                if (!wakeLock.isHeld() || now - wakeAcquiredAt > 20 * 60_000L) {
                    wakeLock.acquire(30 * 60_000L);
                    wakeAcquiredAt = now;
                }
            }
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = service.getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                if (wifiLock == null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "rabbit:screen-share-wifi");
                    wifiLock.setReferenceCounted(false);
                }
                if (!wifiLock.isHeld()) wifiLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        wakeAcquiredAt = 0L;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {}
    }

    private void attachAnchor(Context service) {
        if (anchorView != null) return;
        try {
            Context host = service;
            if (Build.VERSION.SDK_INT >= 30) {
                DisplayManager dm = service.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    host = service.createDisplayContext(display).createWindowContext(
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                }
            }
            WindowManager wm = host.getSystemService(WindowManager.class);
            if (wm == null) return;
            View pixel = new View(host);
            pixel.setBackgroundColor(Color.argb(1, 255, 255, 255));
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    1, 1, 0, 0,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.alpha = 0.01f;
            wm.addView(pixel, params);
            anchorWindowManager = wm;
            anchorView = pixel;
        } catch (Throwable ignored) {
            anchorView = null;
            anchorWindowManager = null;
        }
    }

    private void detachAnchor() {
        if (anchorView == null) return;
        try {
            if (anchorWindowManager != null) anchorWindowManager.removeViewImmediate(anchorView);
        } catch (Throwable ignored) {}
        anchorView = null;
        anchorWindowManager = null;
    }
}
