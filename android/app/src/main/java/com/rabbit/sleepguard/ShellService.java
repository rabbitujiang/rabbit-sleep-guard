package com.rabbit.sleepguard;

import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Runs inside Shizuku's shell-uid process. No Context, no app state. */
public final class ShellService extends IShellService.Stub {
    public ShellService() {}

    @Override public void destroy() {
        System.exit(0);
    }

    @Override public String run(String command) {
        try {
            Process process = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) > 0 && out.size() < 64 * 1024) out.write(buffer, 0, n);
            }
            int code = process.waitFor();
            return code + "\n" + out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception error) {
            return "-1\n" + error;
        }
    }

    /** Streams `screencap -p` PNG bytes through a pipe, so the binder never carries the image. */
    @Override public ParcelFileDescriptor screenshot() {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor write = pipe[1];
            new Thread(() -> {
                Process process = null;
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(write)) {
                    process = new ProcessBuilder("screencap", "-p").start();
                    try (InputStream in = process.getInputStream()) {
                        byte[] buffer = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                    }
                    process.waitFor();
                } catch (Exception ignored) {
                } finally {
                    if (process != null) process.destroy();
                }
            }, "rabbit-screencap").start();
            return pipe[0];
        } catch (Exception error) {
            return null;
        }
    }
}
