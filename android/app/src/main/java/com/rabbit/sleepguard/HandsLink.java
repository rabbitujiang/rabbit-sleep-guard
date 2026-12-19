package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;

/** Talks to the separate 兔酱帮手 app, which alone holds the accessibility service. */
final class HandsLink {
    interface Done { void finish(JSONArray results, JSONObject ui, String jpeg); }

    static final String PACKAGE = "com.rabbit.sleepguard.hands";
    static final String SERVICE = PACKAGE + "/" + PACKAGE + ".HandsAccessibilityService";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile IHands hands;
    private static boolean bound;

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            hands = IHands.Stub.asInterface(binder);
        }
        @Override public void onServiceDisconnected(ComponentName name) { hands = null; }
        @Override public void onBindingDied(ComponentName name) { hands = null; bound = false; }
        @Override public void onNullBinding(ComponentName name) { hands = null; }
    };

    private HandsLink() {}

    static boolean installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    /** What the system settings list says (vivo may delete it from here). */
    static boolean listed(Context context) {
        String value = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return value != null && value.contains(PACKAGE + "/");
    }

    static synchronized void connect(Context context) {
        if (bound || !installed(context)) return;
        try {
            Intent intent = new Intent().setClassName(PACKAGE, PACKAGE + ".HandsService");
            bound = context.getApplicationContext().bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException error) {
            bound = false;
            CrashLog.caught(context, "handsBind", error);
        }
    }

    static synchronized void disconnect(Context context) {
        if (!bound) return;
        bound = false;
        hands = null;
        try { context.getApplicationContext().unbindService(CONNECTION); } catch (IllegalArgumentException ignored) { }
    }

    /** Linked and the helper's accessibility service is live right now. */
    static boolean ready() {
        IHands current = hands;
        if (current == null) return false;
        try { return current.connected(); }
        catch (Exception gone) { hands = null; return false; }
    }

    static String state(Context context) {
        if (!installed(context)) return ShizukuShell.ready() ? "用 Shizuku 帮你点（没装帮手也行）" : "没装兔酱帮手，Shizuku 也没连上";
        if (ready()) return "已连上，可以帮你点";
        if (ShizukuShell.ready()) return "帮手没在跑，改用 Shizuku 帮你点（和 Operit 一样）";
        if (!listed(context)) return "兔酱帮手的无障碍没开";
        return hands == null ? "无障碍已开，正在连接" : "无障碍在名单里，但系统还没启动它";
    }

    static void cancel() {
        IHands current = hands;
        if (current == null) return;
        try { current.cancel(); } catch (Exception ignored) { }
    }

    /** Result is delivered on the main thread; ui == null means failed or dropped. */
    static void steps(JSONArray steps, boolean image, Done done) {
        IHands current = hands;
        if (current == null) { MAIN.post(() -> done.finish(failure("兔酱帮手没连上"), null, null)); return; }
        try {
            current.steps(steps == null ? "[]" : steps.toString(), image, new IHandsCallback.Stub() {
                @Override public void finish(String results, String ui, String jpeg) {
                    MAIN.post(() -> {
                        JSONArray parsedResults;
                        JSONObject parsedUi = null;
                        try { parsedResults = new JSONArray(results == null ? "[]" : results); }
                        catch (Exception bad) { parsedResults = new JSONArray(); }
                        try { if (ui != null) parsedUi = new JSONObject(ui); } catch (Exception ignored) { }
                        done.finish(parsedResults, parsedUi, jpeg);
                    });
                }
            });
        } catch (Exception gone) {
            hands = null;
            MAIN.post(() -> done.finish(failure("兔酱帮手断开了"), null, null));
        }
    }

    static String firstNote(JSONArray results) {
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r != null && !r.optBoolean("ok", true)) return r.optString("note", "失败");
        }
        return null;
    }

    private static JSONArray failure(String note) {
        JSONArray results = new JSONArray();
        try { results.put(new JSONObject().put("ok", false).put("note", note)); } catch (Exception ignored) { }
        return results;
    }
}
