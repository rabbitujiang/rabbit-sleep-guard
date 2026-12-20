package com.rabbit.sleepguard;

import android.app.AppOpsManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;

/** Started from the visible settings activity; never depends on Shizuku or accessibility. */
public final class FloatingRabbitService extends Service {
    private static final int NOTE = 2111;
    private static boolean running;
    private OrbController orb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AppOpsManager.OnOpChangedListener changed = (op, pkg) -> main.post(() -> {
        if (!Settings.canDrawOverlays(this)) stopSelf();
    });

    static void sync(Context context, GuardPreferences prefs) {
        Intent intent = new Intent(context, FloatingRabbitService.class);
        if (!prefs.orbEnabled() || !prefs.configured() || !Settings.canDrawOverlays(context)) {
            context.stopService(intent);
        } else if (!running || !OrbController.showing()) {
            try { context.startForegroundService(intent); }
            catch (RuntimeException e) { CrashLog.caught(context, "startRabbit", e); }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            GuardPreferences prefs = new GuardPreferences(this);
            if (!prefs.orbEnabled() || !prefs.configured() || !Settings.canDrawOverlays(this)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            GuardNotification.foreground(this, NOTE, "悬浮兔子", "正在显示未读提醒 · 点此管理",
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, null);
            Context app = getApplicationContext();
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> ProjectionService.resume(app), 4000);
            if (orb == null) {
                Context host = this;
                if (Build.VERSION.SDK_INT >= 30) {
                    Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
                    host = createDisplayContext(display).createWindowContext(
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                }
                orb = new OrbController(host, host.getSystemService(WindowManager.class),
                        prefs, new GuardApiClient(prefs));
                getSystemService(AppOpsManager.class).startWatchingMode(
                        AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, getPackageName(), changed);
            } else orb.stop();
            running = true;
            orb.start();
            return START_STICKY;
        } catch (RuntimeException e) {
            CrashLog.caught(this, "floatingRabbit", e);
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    @Override public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        try { getSystemService(AppOpsManager.class).stopWatchingMode(changed); }
        catch (RuntimeException ignored) {}
        if (orb != null) orb.stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
