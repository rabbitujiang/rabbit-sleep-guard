package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * Talks to the separate 兔酱帮手 app on demand only, releasing the cross-app binding when idle
 * so vivo's background freezer / security manager does not chain-kill the helper with 兔酱.
 */
final class HandsLink {
    interface Done { void finish(JSONArray results, JSONObject ui, String jpeg); }
    interface AttemptDone { void finish(boolean handled, JSONArray results, JSONObject ui, String jpeg); }

    private static final long BIND_WAIT_MS = 1200L;
    private static final long IDLE_UNBIND_MS = 15_000L;
    static final String PACKAGE = HandsStatus.PACKAGE;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile IHands hands;
    private static Context boundApp;
    private static String bindError = "";
    private static boolean uiVisible = false;
    private static int inFlight = 0;
    private static final List<Runnable> connectWaiters = new ArrayList<>();
    private static final Runnable idleRelease = HandsLink::releaseIfIdle;

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            bindError = "";
            hands = IHands.Stub.asInterface(binder);
            MAIN.post(HandsLink::flushWaiters);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            hands = null;
            MAIN.post(HandsLink::flushWaiters);
        }
        @Override public void onBindingDied(ComponentName name) {
            Context app = boundApp;
            if (app == null) return;
            disconnect(app);
            if (uiVisible && canAttempt(app)) connect(app);
        }
        @Override public void onNullBinding(ComponentName name) {
            if (boundApp != null) disconnect(boundApp);
            bindError = "帮手未提供连接";
            MAIN.post(HandsLink::flushWaiters);
        }
    };

    private HandsLink() {}

    private static synchronized void flushWaiters() {
        if (connectWaiters.isEmpty()) return;
        List<Runnable> copy = new ArrayList<>(connectWaiters);
        connectWaiters.clear();
        for (Runnable waiter : copy) waiter.run();
    }

    static boolean installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    static boolean canAttempt(Context context) {
        return ready() || (installed(context) && !Boolean.FALSE.equals(HandsSettings.listed(context)));
    }

    static synchronized void setUiVisible(Context context, boolean visible) {
        uiVisible = visible;
        MAIN.removeCallbacks(idleRelease);
        if (visible) {
            if (canAttempt(context)) connect(context);
        } else {
            releaseIfIdle();
        }
    }

    private static synchronized void releaseIfIdle() {
        MAIN.removeCallbacks(idleRelease);
        if (!uiVisible && inFlight <= 0 && connectWaiters.isEmpty() && boundApp != null) {
            disconnect(boundApp);
        }
    }

    private static synchronized void scheduleIdleRelease() {
        MAIN.removeCallbacks(idleRelease);
        if (!uiVisible && inFlight <= 0 && connectWaiters.isEmpty() && boundApp != null) {
            MAIN.postDelayed(idleRelease, IDLE_UNBIND_MS);
        }
    }

    static synchronized void connect(Context context) {
        if (boundApp != null || !installed(context)) return;
        Context app = context.getApplicationContext();
        try {
            Intent intent = new Intent().setClassName(PACKAGE, PACKAGE + ".HandsService");
            if (app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE)) {
                boundApp = app;
                bindError = "";
            } else {
                bindError = "无法绑定帮手";
                release(app);
            }
        } catch (RuntimeException error) {
            bindError = "连接失败：" + error.getClass().getSimpleName();
            CrashLog.caught(context, "handsBind", error);
        }
    }

    private static void release(Context app) {
        try { app.unbindService(CONNECTION); } catch (IllegalArgumentException ignored) { }
    }

    static synchronized void disconnect(Context context) {
        MAIN.removeCallbacks(idleRelease);
        if (boundApp == null) return;
        Context app = boundApp;
        boundApp = null;
        hands = null;
        release(app);
    }

    /** Linked and the helper's accessibility service is live right now. */
    static boolean ready() {
        IHands current = hands;
        if (current == null) return false;
        try {
            boolean connected = current.connected();
            bindError = "";
            return connected;
        } catch (Exception gone) {
            bindError = "帮手通信失败：" + gone.getClass().getSimpleName();
            return false;
        }
    }

    static String state(Context context, boolean ready) {
        if (!installed(context)) return "未安装兔酱帮手";
        Boolean listed = HandsSettings.listed(context);
        if (!Boolean.FALSE.equals(listed) && boundApp == null && uiVisible) {
            connect(context);
        }
        String detail = HandsStatus.describe(listed, hands != null && bindError.isEmpty(), ready);
        return detail + (bindError.isEmpty() ? "" : " · " + bindError);
    }

    static void cancel() {
        IHands current = hands;
        if (current == null) return;
        try { current.cancel(); } catch (Exception ignored) { }
    }

    /** Binds on demand if needed, runs steps if accessibility is live, and schedules idle unbind. */
    static void trySteps(Context context, JSONArray steps, boolean image, AttemptDone done) {
        if (!canAttempt(context)) {
            MAIN.post(() -> done.finish(false, null, null, null));
            return;
        }
        if (ready()) {
            dispatchBoundSteps(steps, image, done);
            return;
        }
        synchronized (HandsLink.class) {
            connect(context);
            if (boundApp == null) {
                MAIN.post(() -> done.finish(false, null, null, null));
                return;
            }
            final boolean[] settled = {false};
            Runnable check = () -> {
                synchronized (HandsLink.class) {
                    if (settled[0]) return;
                    settled[0] = true;
                }
                if (ready()) {
                    dispatchBoundSteps(steps, image, done);
                } else {
                    releaseIfIdle();
                    MAIN.post(() -> done.finish(false, null, null, null));
                }
            };
            connectWaiters.add(check);
            MAIN.postDelayed(() -> {
                boolean removed;
                synchronized (HandsLink.class) {
                    removed = connectWaiters.remove(check);
                }
                if (removed) check.run();
            }, BIND_WAIT_MS);
        }
    }

    private static void dispatchBoundSteps(JSONArray steps, boolean image, AttemptDone done) {
        IHands current = hands;
        if (current == null) {
            releaseIfIdle();
            MAIN.post(() -> done.finish(false, null, null, null));
            return;
        }
        synchronized (HandsLink.class) {
            inFlight++;
            MAIN.removeCallbacks(idleRelease);
        }
        final boolean[] completed = {false};
        Runnable markFinished = () -> {
            synchronized (HandsLink.class) {
                if (completed[0]) return;
                completed[0] = true;
                inFlight = Math.max(0, inFlight - 1);
            }
            scheduleIdleRelease();
        };
        try {
            current.steps(steps == null ? "[]" : steps.toString(), image, new IHandsCallback.Stub() {
                @Override public void finish(String results, String ui, String jpeg) {
                    markFinished.run();
                    MAIN.post(() -> {
                        JSONArray parsedResults;
                        JSONObject parsedUi = null;
                        try { parsedResults = new JSONArray(results == null ? "[]" : results); }
                        catch (Exception bad) { parsedResults = new JSONArray(); }
                        try { if (ui != null) parsedUi = new JSONObject(ui); } catch (Exception ignored) { }
                        done.finish(true, parsedResults, parsedUi, jpeg);
                    });
                }
            });
        } catch (Exception gone) {
            markFinished.run();
            MAIN.post(() -> done.finish(false, null, null, null));
        }
    }

    static String firstNote(JSONArray results) {
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r != null && !r.optBoolean("ok", true)) return r.optString("note", "失败");
        }
        return null;
    }
}
