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

import rikka.shizuku.Shizuku;

/** Shell access through Shizuku. Every call is safe when Shizuku is missing or stopped. */
final class ShizukuShell {
    interface Done { void complete(boolean ok, String output); }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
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

    interface Frame { void complete(Bitmap frame); }

    /** Operit-style `screencap` through Shizuku: no consent dialog, survives screen off. */
    static void screenshot(Frame done) {
        WORKER.execute(() -> {
            IShellService shell = service;
            Bitmap frame = null;
            if (shell != null) {
                try (ParcelFileDescriptor read = shell.screenshot()) {
                    if (read != null) {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1 << 20);
                        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(read.dup())) {
                            byte[] buffer = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buffer)) > 0 && bytes.size() < 40 * 1024 * 1024) bytes.write(buffer, 0, n);
                        }
                        byte[] png = bytes.toByteArray();
                        if (png.length > 0) frame = BitmapFactory.decodeByteArray(png, 0, png.length);
                    }
                } catch (Exception error) {
                    service = null;
                }
            }
            done.complete(frame);
        });
    }

    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
