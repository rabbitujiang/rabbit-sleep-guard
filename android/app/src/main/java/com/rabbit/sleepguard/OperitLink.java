package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int TX_TAKE_SCREENSHOT = IBinder.FIRST_CALL_TRANSACTION + 7;      // 8
    private static final int TX_IS_ENABLED = IBinder.FIRST_CALL_TRANSACTION + 8;           // 9
    private static final int TX_GET_CURRENT_ACTIVITY = IBinder.FIRST_CALL_TRANSACTION + 9; // 10

    private static final long BIND_WAIT_MS = 1500L;
    private static final long IDLE_UNBIND_MS = 15_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService SCREENSHOT_WORKER = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean capturing = new AtomicBoolean();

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

        boolean takeScreenshot(String path, String format) throws RemoteException {
            return transactBoolean(TX_TAKE_SCREENSHOT, data -> {
                data.writeString(path == null ? "" : path);
                data.writeString(format == null ? "jpg" : format);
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

    static boolean storageReady() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    static boolean canScreenshot(Context context) {
        return Build.VERSION.SDK_INT >= 30 && installed(context) && storageReady();
    }

    /** True only when currently bound to Operit and its accessibility switch is confirmed off. */
    static boolean knownAccessibilityOff() {
        IBinder current = remote;
        if (current == null || !current.isBinderAlive()) return false;
        return !ready();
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
                if (remote == null && ShizukuShell.ready()) {
                    KeepAliveHelper.wakeOperitViaShizuku(() -> {
                        synchronized (OperitLink.class) {
                            if (remote == null && boundApp == app) {
                                try {
                                    app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE);
                                } catch (RuntimeException ignored) {}
                            }
                        }
                    });
                }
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
        if (!installed(context)) return "未安装 Operit Access 插件";
        if (boundApp == null && uiVisible) connect(context);
        if (ready) {
            return storageReady()
                    ? "无障碍已就绪 · 已借道 Access 插件（支持静默看屏幕、点屏幕与中文输入）"
                    : "无障碍已就绪 · 已借道 Access 插件（可点屏幕与输中文；看屏幕需在 ② 授权一次文件读取）";
        }
        String base = remote == null ? "已检测到 Access 插件 · 正在连接…" : "Access 插件已连接 · 请保持其无障碍开启";
        return base + (bindError.isEmpty() ? "" : " · " + bindError);
    }

    private interface BinderCallback { void onBinder(IBinder binder); }

    private static void withBinder(Context context, BinderCallback callback) {
        IBinder current = remote;
        if (current != null && current.isBinderAlive()) {
            callback.onBinder(current);
            return;
        }
        IBinder fastBound = null;
        synchronized (OperitLink.class) {
            IBinder recheck = remote;
            if (recheck != null && recheck.isBinderAlive()) {
                fastBound = recheck;
            } else {
                disconnect(context);
                connect(context);
                if (boundApp == null) {
                    MAIN.post(() -> callback.onBinder(null));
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
                        callback.onBinder(bound);
                    } else {
                        releaseIfIdle();
                        callback.onBinder(null);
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
                return;
            }
        }
        callback.onBinder(fastBound);
    }

    static void screenshot(Context context, ProjectionService.FrameCallback done) {
        if (Build.VERSION.SDK_INT < 30) {
            done.complete(null, "access_api_unsupported");
            return;
        }
        if (!installed(context)) {
            done.complete(null, "access_not_installed");
            return;
        }
        if (!storageReady()) {
            done.complete(null, "access_storage_permission_required");
            return;
        }
        if (!capturing.compareAndSet(false, true)) {
            done.complete(null, "access_capture_busy");
            return;
        }
        withBinder(context.getApplicationContext(), binder -> {
            if (binder == null || !binder.isBinderAlive()) {
                capturing.set(false);
                done.complete(null, "access_bind_timeout");
                return;
            }
            synchronized (OperitLink.class) {
                inFlight++;
                MAIN.removeCallbacks(idleRelease);
            }
            SCREENSHOT_WORKER.execute(() -> {
                Bitmap frame = null;
                String error = "access_capture_failed";
                File temp = null;
                try {
                    Session session = new Session(binder);
                    if (!session.isEnabled()) {
                        error = "access_service_disabled";
                    } else {
                        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        File dir = new File(downloads, "Operit/cleanOnExit");
                        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                            error = "access_dir_unavailable";
                        } else {
                            ensureNoMediaAndSweep(dir);
                            temp = new File(dir, "rabbit_frame_" + System.currentTimeMillis()
                                    + "_" + SystemClock.elapsedRealtimeNanos() + ".jpg");
                            boolean ok = session.takeScreenshot(temp.getAbsolutePath(), "jpg");
                            if (!ok) {
                                error = "access_capture_rejected";
                            } else {
                                frame = BitmapFactory.decodeFile(temp.getAbsolutePath());
                                error = frame != null ? null
                                        : (temp.exists() ? "access_decode_failed" : "access_file_missing");
                            }
                        }
                    }
                } catch (RemoteException disconnected) {
                    error = "access_disconnected";
                } catch (Exception | OutOfMemoryError failed) {
                    if (frame != null) frame.recycle();
                    frame = null;
                    error = "access_read_failed";
                } finally {
                    if (temp != null) {
                        try { if (temp.exists()) temp.delete(); } catch (Exception ignored) {}
                    }
                    synchronized (OperitLink.class) {
                        inFlight = Math.max(0, inFlight - 1);
                    }
                    scheduleIdleRelease();
                    capturing.set(false);
                }
                done.complete(frame, error);
            });
        });
    }

    private static void ensureNoMediaAndSweep(File dir) {
        try {
            File nomedia = new File(dir, ".nomedia");
            if (!nomedia.exists()) nomedia.createNewFile();
            File[] children = dir.listFiles();
            if (children == null) return;
            long cutoff = System.currentTimeMillis() - 30_000L;
            for (File child : children) {
                String name = child.getName();
                if (name.startsWith("rabbit_frame_") && name.endsWith(".jpg") && child.lastModified() < cutoff) {
                    try { child.delete(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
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
        Context app = context.getApplicationContext();
        withBinder(app, binder -> {
            if (binder != null && binder.isBinderAlive()) {
                dispatchOnWorker(app, binder, steps, allowed, done);
            } else {
                MAIN.post(() -> done.finish(false, null, null, null));
            }
        });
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
