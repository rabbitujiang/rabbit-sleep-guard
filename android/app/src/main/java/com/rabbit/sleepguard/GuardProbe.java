package com.rabbit.sleepguard;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

/** One minute, user initiated. Only integer flags and lifecycle codes, never window contents. */
final class GuardProbe {
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final long LIMIT = 60_000L;
    private static long start;
    private static boolean running, uploading, pending, visible;
    private static int lastSwitch, seq;
    private static JSONArray rows;
    private static Context app;
    private static SharedPreferences store;
    private static GuardApiClient client;
    private static final Runnable tick = () -> event("sample");

    static int setting(Context c) {
        try {
            ComponentName self = new ComponentName(c, GuardAccessibilityService.class);
            String enabled = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return -1;
            for (String name : enabled.split(":"))
                if (self.equals(ComponentName.unflattenFromString(name))) return 1;
            return 0;
        } catch (RuntimeException unavailable) { return -1; }
    }

    static void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        store = app.getSharedPreferences("guard_probe", Context.MODE_PRIVATE);
        client = new GuardApiClient(new GuardPreferences(app));
        start = store.getLong("start", 0);
        long age = System.currentTimeMillis() - start;
        if (start == 0 || age < 0 || age > 600_000L) return;
        try {
            rows = new JSONArray(store.getString("rows","[]"));
            seq = store.getInt("seq", 0);
            running = store.getBoolean("running", false);
            if (running) {
                int reason = -1;
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        for (ApplicationExitInfo info : app.getSystemService(ActivityManager.class)
                                .getHistoricalProcessExitReasons(app.getPackageName(), 0, 5)) {
                            if (info.getTimestamp() >= start && info.getTimestamp() <= start + LIMIT
                                    && app.getPackageName().equals(info.getProcessName())) {
                                reason = info.getReason();
                                break;
                            }
                        }
                    } catch (RuntimeException ignored) {}
                }
                record("restart", reason);
            } else if (store.getBoolean("pending", false)) send();
        } catch (Exception ignored) { running = false; }
    }

    static boolean begin() {
        if (running || uploading || !new GuardPreferences(app).configured()) return false;
        start = System.currentTimeMillis();
        seq = 0;
        rows = new JSONArray();
        running = true;
        event("start");
        return true;
    }

    static String label() {
        if (running) return "诊断中 · 现在切到其他应用";
        if (uploading) return "诊断结果发送中";
        if (store != null && start > 0 && System.currentTimeMillis() - start < 600_000L)
            return store.getBoolean("pending", false) ? "诊断未送达 · 点此重新测试" : "诊断已送达 · 点此重新测试";
        return "开始 60 秒无障碍诊断";
    }

    static void visible(boolean value) {
        visible = value;
        event(value ? "show" : "hide");
        if (value && !running && !uploading && rows != null && store.getBoolean("pending",false)) send();
    }

    static void event(String code) { record(code, -1); }

    private static void record(String code, int reason) {
        if (!running) return;
        long elapsed = System.currentTimeMillis() - start;
        int enabled = setting(app);
        running = elapsed >= 0 && elapsed < LIMIT;
        if ("sample".equals(code)) {
            if (!running) code = "end";
            else if (enabled != lastSwitch) code = "switch";
            else code = "tick";
        }
        lastSwitch = enabled;
        long ms = Math.max(0, Math.min(elapsed, 600_000L));
        if (!"tick".equals(code) || rows.length() == 0 || ms / 5000 > rows.optJSONArray(rows.length()-1).optLong(0) / 5000) {
            rows.put(new JSONArray().put(ms).put(code).put(enabled).put(GuardHealth.connected()?1:0)
                    .put(visible?1:0).put(reason));
            if (rows.length() > 96) rows.remove(1);
            seq++;
            store.edit().putLong("start",start).putInt("seq",seq).putBoolean("running",running)
                    .putBoolean("pending",true).putString("rows",rows.toString()).apply();
            send();
        }
        main.removeCallbacks(tick);
        if (running) main.postDelayed(tick, 500);
    }

    private static void send() {
        if (uploading) { pending = true; return; }
        try {
            JSONObject payload = new JSONObject().put("start",start).put("seq",seq)
                    .put("done",!running).put("rows",new JSONArray(rows.toString()));
            uploading = true;
            client.probe(payload, result -> main.post(() -> {
                uploading = false;
                if (pending) { pending = false; send(); }
                else if (result.requestOk) store.edit().putBoolean("pending",false).apply();
            }));
        } catch (Exception ignored) { uploading = false; }
    }
}
