package com.rabbit.sleepguard;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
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
}
