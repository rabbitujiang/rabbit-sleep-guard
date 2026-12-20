package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Bridges on demand to the standalone Operit accessibility provider app
 * (com.ai.assistance.operit.provider) when installed and enabled on the phone,
 * bypassing vivo's same-certificate blacklist against 兔酱帮手.
 */
final class OperitLink {
    static final String PACKAGE = "com.ai.assistance.operit.provider";
    static final String MAIN_ACTIVITY = PACKAGE + ".MainComposeActivity";
    private static final String SERVICE_CLASS = PACKAGE + ".RemoteBinderService";
    static final String DESCRIPTOR = PACKAGE + ".IAccessibilityProvider";

    private static final int TX_GET_UI_HIERARCHY = IBinder.FIRST_CALL_TRANSACTION;         // 1
    private static final int TX_PERFORM_CLICK = IBinder.FIRST_CALL_TRANSACTION + 1;        // 2
    private static final int TX_PERFORM_LONG_PRESS = IBinder.FIRST_CALL_TRANSACTION + 2;   // 3
    private static final int TX_PERFORM_GLOBAL_ACTION = IBinder.FIRST_CALL_TRANSACTION + 3;// 4
    private static final int TX_PERFORM_SWIPE = IBinder.FIRST_CALL_TRANSACTION + 4;        // 5
    private static final int TX_FIND_FOCUSED_NODE_ID = IBinder.FIRST_CALL_TRANSACTION + 5; // 6
    private static final int TX_SET_TEXT_ON_NODE = IBinder.FIRST_CALL_TRANSACTION + 6;     // 7
    private static final int TX_IS_ENABLED = IBinder.FIRST_CALL_TRANSACTION + 8;           // 9
    private static final int TX_GET_CURRENT_ACTIVITY = IBinder.FIRST_CALL_TRANSACTION + 9; // 10

    private static final long BIND_WAIT_MS = 1500L;
    private static final long IDLE_UNBIND_MS = 15_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile IBinder remote;
    private static Context boundApp;
    private static String bindError = "";
    private static boolean uiVisible = false;
    private static int inFlight = 0;
    private static volatile Thread activeWorker;
    private static final List<Runnable> connectWaiters = new ArrayList<>();
    private static final Runnable idleRelease = OperitLink::releaseIfIdle;

    static final class Session {
        private final IBinder binder;

        Session(IBinder binder) {
            this.binder = binder;
        }

        boolean isEnabled() throws RemoteException {
            return transactBoolean(TX_IS_ENABLED, null);
        }

        String getUiHierarchy() throws RemoteException {
            return transactString(TX_GET_UI_HIERARCHY);
        }

        String findFocusedNodeId() throws RemoteException {
            return transactString(TX_FIND_FOCUSED_NODE_ID);
        }

        String getCurrentActivityName() throws RemoteException {
            return transactString(TX_GET_CURRENT_ACTIVITY);
        }

        boolean performClick(int x, int y) throws RemoteException {
            return transactBoolean(TX_PERFORM_CLICK, data -> {
                data.writeInt(x);
                data.writeInt(y);
            });
        }

        boolean performLongPress(int x, int y) throws RemoteException {
            return transactBoolean(TX_PERFORM_LONG_PRESS, data -> {
                data.writeInt(x);
                data.writeInt(y);
            });
        }

        boolean performGlobalAction(int actionId) throws RemoteException {
            return transactBoolean(TX_PERFORM_GLOBAL_ACTION, data -> data.writeInt(actionId));
        }

        boolean performSwipe(int startX, int startY, int endX, int endY, long durationMs) throws RemoteException {
            return transactBoolean(TX_PERFORM_SWIPE, data -> {
                data.writeInt(startX);
                data.writeInt(startY);
                data.writeInt(endX);
                data.writeInt(endY);
                data.writeLong(durationMs);
            });
        }

        boolean setTextOnNode(String nodeBoundsId, String text) throws RemoteException {
            return transactBoolean(TX_SET_TEXT_ON_NODE, data -> {
                data.writeString(nodeBoundsId == null ? "" : nodeBoundsId);
                data.writeString(text == null ? "" : text);
            });
        }

        private interface ParcelWriter { void write(Parcel data); }

        private boolean transactBoolean(int code, ParcelWriter writer) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                if (writer != null) writer.write(data);
                if (!binder.transact(code, data, reply, 0)) return false;
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        private String transactString(int code) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                if (!binder.transact(code, data, reply, 0)) return "";
                reply.readException();
                return reply.readString();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            bindError = "";
            remote = binder;
            MAIN.post(OperitLink::flushWaiters);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            remote = null;
            MAIN.post(OperitLink::flushWaiters);
        }
        @Override public void onBindingDied(ComponentName name) {
            Context app = boundApp;
            if (app == null) return;
            disconnect(app);
            if (uiVisible && installed(app)) connect(app);
        }
        @Override public void onNullBinding(ComponentName name) {
            if (boundApp != null) disconnect(boundApp);
            bindError = "Operit 插件未返回连接";
            MAIN.post(OperitLink::flushWaiters);
        }
    };

    private OperitLink() {}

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
        return ready() || installed(context);
    }

    static synchronized void setUiVisible(Context context, boolean visible) {
        uiVisible = visible;
        MAIN.removeCallbacks(idleRelease);
        if (visible) {
            if (installed(context)) connect(context);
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
            Intent intent = new Intent(DESCRIPTOR).setClassName(PACKAGE, SERVICE_CLASS);
            if (app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE)) {
                boundApp = app;
                bindError = "";
            } else {
                bindError = "无法绑定 Operit 插件";
                release(app);
            }
        } catch (RuntimeException error) {
            bindError = "连接 Operit 失败：" + error.getClass().getSimpleName();
            CrashLog.caught(context, "operitBind", error);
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
        remote = null;
        release(app);
    }

    static boolean ready() {
        IBinder current = remote;
        if (current == null || !current.isBinderAlive()) return false;
        try {
            boolean ok = new Session(current).isEnabled();
            bindError = "";
            return ok;
        } catch (Exception error) {
            bindError = "Operit 通信异常：" + error.getClass().getSimpleName();
            return false;
        }
    }

    static String state(Context context, boolean ready) {
        if (!installed(context)) return "未安装 Operit 插件";
        if (boundApp == null && uiVisible) connect(context);
        if (ready) return "无障碍已就绪 · 已借道 Operit 插件（支持点屏幕与中文输入）";
        String base = remote == null ? "已检测到 Operit 插件 · 正在连接…" : "Operit 插件已连接 · 请保持其无障碍开启";
        return base + (bindError.isEmpty() ? "" : " · " + bindError);
    }

    static void cancel() {
        Thread worker = activeWorker;
        if (worker != null) worker.interrupt();
    }

    static void trySteps(Context context, JSONArray steps, BooleanSupplier allowed, HandsLink.AttemptDone done) {
        if (!installed(context)) {
            MAIN.post(() -> done.finish(false, null, null, null));
            return;
        }
        IBinder current = remote;
        if (current != null && current.isBinderAlive()) {
            dispatchOnWorker(context.getApplicationContext(), current, steps, allowed, done);
            return;
        }
        synchronized (OperitLink.class) {
            if (remote == null || !remote.isBinderAlive()) disconnect(context);
            connect(context);
            if (boundApp == null) {
                MAIN.post(() -> done.finish(false, null, null, null));
                return;
            }
            final boolean[] settled = {false};
            Runnable check = () -> {
                synchronized (OperitLink.class) {
                    if (settled[0]) return;
                    settled[0] = true;
                }
                IBinder bound = remote;
                if (bound != null && bound.isBinderAlive()) {
                    dispatchOnWorker(context.getApplicationContext(), bound, steps, allowed, done);
                } else {
                    releaseIfIdle();
                    MAIN.post(() -> done.finish(false, null, null, null));
                }
            };
            connectWaiters.add(check);
            MAIN.postDelayed(() -> {
                boolean removed;
                synchronized (OperitLink.class) {
                    removed = connectWaiters.remove(check);
                }
                if (removed) check.run();
            }, BIND_WAIT_MS);
        }
    }

    private static void dispatchOnWorker(Context app, IBinder binder, JSONArray steps,
                                         BooleanSupplier allowed, HandsLink.AttemptDone done) {
        synchronized (OperitLink.class) {
            inFlight++;
            MAIN.removeCallbacks(idleRelease);
        }
        final boolean[] finished = {false};
        Runnable markFinished = () -> {
            synchronized (OperitLink.class) {
                if (finished[0]) return;
                finished[0] = true;
                inFlight = Math.max(0, inFlight - 1);
            }
            scheduleIdleRelease();
        };
        Thread worker = new Thread(() -> {
            activeWorker = Thread.currentThread();
            try {
                Session session = new Session(binder);
                if (!session.isEnabled()) {
                    markFinished.run();
                    MAIN.post(() -> done.finish(false, null, null, null));
                    return;
                }
                OperitOperator operator = new OperitOperator(app, session, allowed);
                OperitOperator.Outcome outcome = operator.execute(steps);
                markFinished.run();
                MAIN.post(() -> done.finish(true, outcome.results, outcome.ui, null));
            } catch (Exception error) {
                markFinished.run();
                MAIN.post(() -> done.finish(false, null, null, null));
            } finally {
                if (activeWorker == Thread.currentThread()) activeWorker = null;
            }
        }, "rabbit-operit-operator");
        worker.start();
    }
}
