package com.rabbit.sleepguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import rikka.shizuku.Shizuku;

/**
 * Guard path that does not depend on accessibility. Watches the foreground app through usage
 * events and, through Shizuku's shell access, force-stops a blocked app and opens the guard page.
 */
public final class ShizukuGuardService extends Service {
    private static final String CHANNEL = "shizuku_guard";
    private static final int NOTE_ID = 2110;
    private static final long TICK_MS = 1_000L;
    private static final long STATUS_SYNC_MS = 3 * 60_000L;

    static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private GuardPreferences preferences;
    private GuardApiClient api;
    private UsageStatsManager usage;
    private long lastQuery;
    private long lastHandledEvent;
    private long lastStatusSync;
    private long lastShareResumeCheck;
    private boolean inFlight;
    private boolean usageGrantTried;
    private String shownState = "";

    private final Shizuku.OnBinderReceivedListener binderReceived = () -> main.post(() -> {
        ShizukuShell.forget();
        ShizukuShell.connect(this);
    });
    private final Shizuku.OnBinderDeadListener binderDead = () -> main.post(ShizukuShell::forget);

    static void start(Context context) {
        new GuardPreferences(context).setShizukuGuard(true);
        Intent intent = new Intent(context, ShizukuGuardService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void stop(Context context) {
        new GuardPreferences(context).setShizukuGuard(false);
        context.stopService(new Intent(context, ShizukuGuardService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
        preferences = new GuardPreferences(this);
        api = new GuardApiClient(preferences);
        usage = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        createChannel();
        Notification note = notification("正在连接 Shizuku…");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTE_ID, note);
        }
        running = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived);
            Shizuku.addBinderDeadListener(binderDead);
        } catch (Throwable error) {
            CrashLog.caught(this, "shizukuListeners", error);
        }
        main.post(tick);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!preferences.shizukuGuard()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        try {
            Shizuku.removeBinderReceivedListener(binderReceived);
            Shizuku.removeBinderDeadListener(binderDead);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                step();
            } catch (Throwable error) {
                CrashLog.caught(ShizukuGuardService.this, "shizukuTick", error);
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    private void step() {
        ShizukuShell.connect(this);
        if (ShizukuShell.ready()) {
            KeepAliveHelper.applyShizukuExemptions(this);
        }
        if (ShizukuShell.ready() && !usageGrantTried && !UsageSync.hasAccess(this)) {
            usageGrantTried = true;
            ShizukuShell.run("appops set " + getPackageName() + " GET_USAGE_STATS allow", null);
        }
        String state = ShizukuShell.state();
        if (!state.equals(shownState)) {
            shownState = state;
            getSystemService(NotificationManager.class).notify(NOTE_ID, notification(state));
        }
        long now = System.currentTimeMillis();
        if (now - lastShareResumeCheck > 10_000L) {
            lastShareResumeCheck = now;
            ProjectionService.resume(this);
        }
        if (preferences.configured() && now - lastStatusSync > STATUS_SYNC_MS) {
            lastStatusSync = now;
            api.status(result -> {});
        }
        String opened = newlyOpened(now);
        // When accessibility is alive it already guards; never count one opening twice.
        if (opened != null && !GuardHealth.ready()) handle(opened);
    }

    /** The most recent app brought to the front since the previous check, or null. */
    private String newlyOpened(long now) {
        if (usage == null) return null;
        long from = lastQuery == 0 ? now - 10_000L : lastQuery - 2_000L;
        lastQuery = now;
        UsageEvents events;
        try {
            events = usage.queryEvents(from, now);
        } catch (RuntimeException error) {
            return null;
        }
        if (events == null) return null;
        String latest = null;
        long latestAt = lastHandledEvent;
        UsageEvents.Event event = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            if (event.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            if (event.getTimeStamp() <= latestAt) continue;
            latestAt = event.getTimeStamp();
            latest = event.getPackageName();
        }
        if (latest == null) return null;
        lastHandledEvent = latestAt;
        return latest;
    }

    private void handle(String packageName) {
        if (packageName.equals(getPackageName()) || !preferences.configured()) return;
        if (!preferences.blockedPackages().contains(packageName)) return;
        if (inFlight) return;
        inFlight = true;
        String appName = appLabel(packageName);
        api.blocked(appName, packageName, "android_shizuku", result -> main.post(() -> {
            inFlight = false;
            if (result.requestOk && result.active && !result.ignored) {
                GuardNotification.showActive(this, result.attempts);
                enforce(packageName, appName, result.attempts, result.unlocksRevoked);
            } else if (!result.requestOk && preferences.cachedActive()) {
                int attempts = Math.max(1, preferences.attempts() + 1);
                enforce(packageName, appName, attempts, preferences.unlocksRevoked());
            }
        }));
    }

    private void enforce(String packageName, String appName, int attempts, boolean revoked) {
        preferences.showGuardPage(appName);
        if (!ShizukuShell.ready()) {
            enforceFallback(appName, attempts, revoked, "Shizuku 未连接");
            return;
        }
        String page = "am start -W -n " + getPackageName() + "/" + ShizukuGuardActivity.class.getName()
                + " --ei attempts " + attempts + " --ez revoked " + revoked;
        // Each step must succeed; the receipt only claims a catch that really happened.
        String command = "am force-stop " + ShizukuShell.quote(packageName) + " && " + page;
        ShizukuShell.run(command, (ok, output) -> main.post(() -> {
            if (ok && output != null && !output.contains("Error")) {
                GuardNotification.caught(this, appName, attempts);
            } else {
                enforceFallback(appName, attempts, revoked, "Shizuku 命令失败");
                CrashLog.caught(this, "shizukuEnforce",
                        new IllegalStateException(String.valueOf(output).trim()));
            }
        }));
    }

    /** Without shell access Android may refuse this background start; say so honestly. */
    private void enforceFallback(String appName, int attempts, boolean revoked, String reason) {
        try {
            startActivity(ShizukuGuardActivity.intent(this, attempts, revoked));
        } catch (RuntimeException error) {
            CrashLog.caught(this, "guardPageFallback", error);
        }
        getSystemService(NotificationManager.class).notify(NOTE_ID,
                notification("没能关掉“" + appName + "”：" + reason));
        shownState = ShizukuShell.state();
    }

    private String appLabel(String packageName) {
        try {
            PackageManager manager = getPackageManager();
            ApplicationInfo info = manager.getApplicationInfo(packageName, 0);
            return manager.getApplicationLabel(info).toString();
        } catch (Exception ignored) {
            return packageName;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Shizuku 守卫", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("不依赖无障碍的守卫常驻通知");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification notification(String state) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_guard)
                .setContentTitle("Shizuku 守卫在线")
                .setContentText(state)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pending)
                .build();
    }
}
