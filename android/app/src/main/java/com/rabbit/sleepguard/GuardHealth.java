package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Local only. Never infer a live system bind from a previous process or a server heartbeat. */
final class GuardHealth {
    private static boolean connected;
    private static boolean ready;
    private static String stage = "";
    private static long since;

    static boolean ready() { return connected && ready; }

    static void phase(String label, boolean canGuard) {
        stage = label;
        ready = canGuard;
    }

    static void attached(Context context) {
        since = android.os.SystemClock.elapsedRealtime();
        phase("轻量连接", false);
        record(context, stage, true);
    }

    static void detached(Context context, String event) {
        long ms = android.os.SystemClock.elapsedRealtime() - since;
        String suffix = connected ? " · " + stage + " · " + ms + " ms" : "";
        phase("", false);
        record(context, event + suffix, false);
    }
    private static final String FILE = "guard_health_v1";

    private GuardHealth() {}

    static boolean connected() { return connected; }

    static void record(Context context, String event, boolean live) {
        connected = live;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        SharedPreferences prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        String line = time + " " + event;
        String previous = prefs.getString("events", "");
        String[] lines = previous.split("\n");
        StringBuilder next = new StringBuilder();
        for (int i = Math.max(0, lines.length - 3); i < lines.length; i++) {
            if (!lines[i].isEmpty()) next.append(lines[i]).append('\n');
        }
        prefs.edit().putString("events", next.append(line).toString()).apply();
    }

    static String events(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("events", "暂无服务启动记录");
    }

    static String status(Context context) {
        if (connected) return "无障碍已连接 · " + stage;
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            ComponentName self = new ComponentName(context, GuardAccessibilityService.class);
            if (enabled != null) {
                for (String name : enabled.split(":")) {
                    if (self.equals(ComponentName.unflattenFromString(name))) return "开关已开 · 服务未连接";
                }
            }
            return "无障碍开关未开启";
        } catch (SecurityException denied) {
            return "服务未连接 · 无法读取开关";
        }
    }
}
