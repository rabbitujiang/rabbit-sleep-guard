package com.rabbit.sleepguard;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Keeps the last crash on disk so the next launch can send it to the server.
 * Without this a crash inside the accessibility service leaves no trace and the
 * phone just switches the service off again.
 */
final class CrashLog {
    private static final String FILE = "last-crash.txt";
    private static final int MAX_CHARS = 12_000;
    private static volatile boolean installed;

    private CrashLog() {
    }

    static synchronized void install(Context context) {
        if (installed) return;
        installed = true;
        Context app = context.getApplicationContext();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            write(app, "fatal", thread.getName(), error);
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    /** Records an error that was caught, so the service keeps running but we still learn about it. */
    static void caught(Context context, String where, Throwable error) {
        write(context.getApplicationContext(), "caught:" + where, Thread.currentThread().getName(), error);
    }

    private static void write(Context context, String kind, String thread, Throwable error) {
        try {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            String text = "kind=" + kind
                    + "\nthread=" + thread
                    + "\nat=" + System.currentTimeMillis()
                    + "\nversion=" + BuildConfig.VERSION_NAME
                    + "\ndevice=" + Build.MANUFACTURER + " " + Build.MODEL + " sdk" + Build.VERSION.SDK_INT
                    + "\n\n" + trace;
            if (text.length() > MAX_CHARS) text = text.substring(0, MAX_CHARS);
            File file = new File(context.getFilesDir(), FILE);
            // Append so a caught error followed by a fatal one keeps both.
            try (FileOutputStream out = new FileOutputStream(file, file.length() < MAX_CHARS * 3L)) {
                out.write((text + "\n-----\n").getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
        } catch (Throwable ignored) {
        }
    }

    static void reportPending(Context context, GuardApiClient api) {
        File file = new File(context.getApplicationContext().getFilesDir(), FILE);
        if (!file.exists() || file.length() == 0) return;
        String text;
        try {
            text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return;
        }
        JSONObject body = new JSONObject();
        try {
            body.put("text", text);
            body.put("version", BuildConfig.VERSION_NAME);
        } catch (Exception ignored) {
        }
        api.crash(body, result -> {
            if (result.requestOk) file.delete();
        });
    }
}
