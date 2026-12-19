package com.rabbit.sleepguard;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

/** A system-owned connection, not the lifetime of the entire app. All calls on main. */
public final class GuardAccessibilityService extends AccessibilityService {
    private static final long QUIET_MS = 10_000L;
    private static final long ORB_MS = 12_000L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Link current;

    @Override public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
        GuardProbe.init(this);
        GuardProbe.event("create");
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        if (current != null) return;
        current = new Link();
        GuardHealth.attached(this);
        GuardProbe.event("bind");
        main.post(current);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (current == null || event == null || event.getPackageName() == null) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return;
        String name = event.getPackageName().toString();
        if (current.session != null) current.session.windowChanged(name);
        else if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) current.lastWindow = name;
    }

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent intent) {
        end("系统已解绑");
        GuardProbe.event("unbind");
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        end("服务已停止");
        GuardProbe.event("destroy");
        super.onDestroy();
    }

    private void end(String reason) {
        Link old = current;
        current = null;
        if (old == null) return;
        main.removeCallbacks(old);
        GuardHealth.detached(this, reason);
        old.release();
    }

    private final class Link implements Runnable, ServiceConnection {
        private final long started = SystemClock.uptimeMillis();
        private boolean registered;
        private GuardRuntimeService.LocalBinder binder;
        private GuardSession session;
        private String lastWindow;

        @Override public void run() {
            if (current != this || registered) return;
            // An already active guard must not wait through the diagnostic quiet period.
            long readyAt = started + QUIET_MS;
            if (SystemClock.uptimeMillis() < readyAt
                    && !new GuardPreferences(GuardAccessibilityService.this).cachedActive()) {
                main.postAtTime(this, readyAt);
                return;
            }
            GuardHealth.phase("连接守卫模块", false);
            try {
                Intent intent = new Intent(GuardAccessibilityService.this, GuardRuntimeService.class);
                registered = bindService(intent, this, BIND_AUTO_CREATE);
                if (!registered) {
                    GuardHealth.phase("守卫模块不可用", false);
                    unbindService(this);
                }
            } catch (RuntimeException e) {
                GuardHealth.phase("守卫模块连接失败", false);
                CrashLog.caught(GuardAccessibilityService.this, "bindRuntime", e);
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            if (current != this || !registered) return;
            try {
                binder = (GuardRuntimeService.LocalBinder) service;
                long delay = Math.max(0L, started + ORB_MS - SystemClock.uptimeMillis());
                session = binder.open(GuardAccessibilityService.this, delay);
                String window = lastWindow;
                lastWindow = null;
                if (window != null) session.windowChanged(window);
            } catch (RuntimeException e) {
                GuardHealth.phase("守卫模块启动失败", false);
                CrashLog.caught(GuardAccessibilityService.this, "openRuntime", e);
                release();
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (current != this) return;
            GuardHealth.phase("守卫模块已断开", false);
            release();
        }

        @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
        @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }

        void release() {
            if (binder != null) binder.close(session);
            session = null;
            binder = null;
            lastWindow = null;
            if (registered) {
                registered = false;
                try { unbindService(this); } catch (IllegalArgumentException ignored) {}
            }
        }
    }
}
