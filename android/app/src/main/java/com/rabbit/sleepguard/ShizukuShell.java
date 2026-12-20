package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

/** Shell access through Shizuku. Every call is safe when Shizuku is missing or stopped. */
final class ShizukuShell {
    interface Done { void complete(boolean ok, String output); }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService FRAMES = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean reading = new AtomicBoolean();
    private static volatile IShellService service;
    private static boolean binding;
    private static Shizuku.UserServiceArgs args;

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (binder != null && binder.pingBinder()) service = IShellService.Stub.asInterface(binder);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            binding = false;
            service = null;
        }
    };

    private ShizukuShell() {}

    static boolean running() {
        try { return Shizuku.pingBinder(); } catch (Throwable ignored) { return false; }
    }

    static boolean granted() {
        try {
            return running() && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean ready() { return service != null && granted(); }

    static String state() {
        if (!running()) return "Shizuku 没在运行";
        if (!granted()) return "还没授权给兔酱";
        return service != null ? "已连接" : "正在连接";
    }

    static synchronized void connect(Context context) {
        if (service != null || binding || !granted()) return;
        try {
            if (args == null) {
                args = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), ShellService.class.getName()))
                        .daemon(false)
                        .processNameSuffix("shell")
                        .debuggable(BuildConfig.DEBUG)
                        .version(BuildConfig.VERSION_CODE);
            }
            binding = true;
            Shizuku.bindUserService(args, CONNECTION);
        } catch (Throwable error) {
            binding = false;
            CrashLog.caught(context, "shizukuBind", error);
        }
    }

    static void forget() {
        service = null;
        binding = false;
    }

    static void run(String command, Done done) {
        WORKER.execute(() -> {
            IShellService shell = service;
            if (shell == null) {
                if (done != null) done.complete(false, "not connected");
                return;
            }
            try {
                String result = shell.run(command);
                boolean ok = result != null && result.startsWith("0\n");
                if (done != null) done.complete(ok, result);
            } catch (Exception error) {
                service = null;
                if (done != null) done.complete(false, String.valueOf(error));
            }
        });
    }

    interface Frame { void complete(Bitmap frame, String error); }

    // Do not queue a delayed frame behind unrelated shell commands, or allocate multiple PNG copies.
    static void screenshot(Frame done) {
        screenshot(null, done);
    }

    static void screenshot(Context context, Frame done) {
        if (!granted()) { done.complete(null, "shizuku_not_granted"); return; }
        if (service == null && context != null) connect(context.getApplicationContext());
        if (!reading.compareAndSet(false, true)) { done.complete(null, "shizuku_pipe_busy"); return; }
        FRAMES.execute(() -> {
            Bitmap frame = null;
            String error = "shizuku_pipe_unavailable";
            IShellService shell = service;
            try {
                if (shell == null) {
                    for (int i = 0; i < 30 && shell == null && granted(); i++) {
                        try { Thread.sleep(50); } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        shell = service;
                    }
                }
                if (shell == null) {
                    error = "shizuku_not_connected";
                } else {
                    ParcelFileDescriptor read = shell.screenshot();
                    if (read != null) {
                        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(read)) {
                            ByteArrayOutputStream raw = new ByteArrayOutputStream(262144);
                            byte[] buf = new byte[32768];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                if (raw.size() + n > 24 * 1024 * 1024) throw new IllegalStateException("png_too_large");
                                raw.write(buf, 0, n);
                            }
                            byte[] bytes = raw.toByteArray();
                            int offset = findPngHeader(bytes);
                            if (bytes.length > 8 && offset >= 0) {
                                frame = BitmapFactory.decodeByteArray(bytes, offset, bytes.length - offset);
                            }
                            error = frame == null ? "shizuku_decode_failed" : null;
                        }
                    }
                }
            } catch (android.os.RemoteException disconnected) {
                if (service == shell) service = null;
                error = "shizuku_disconnected";
            } catch (Exception | OutOfMemoryError failed) {
                if (frame != null) frame.recycle();
                frame = null;
                error = "shizuku_read_failed";
            } finally { reading.set(false); }
            done.complete(frame, error);
        });
    }

    private static int findPngHeader(byte[] bytes) {
        int limit = Math.min(bytes.length - 8, 512);
        for (int i = 0; i <= limit; i++) {
            if (bytes[i] == (byte) 0x89 && bytes[i + 1] == 0x50 && bytes[i + 2] == 0x4E && bytes[i + 3] == 0x47
                    && bytes[i + 4] == 0x0D && bytes[i + 5] == 0x0A && bytes[i + 6] == 0x1A && bytes[i + 7] == 0x0A) {
                return i;
            }
        }
        return -1;
    }

    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
