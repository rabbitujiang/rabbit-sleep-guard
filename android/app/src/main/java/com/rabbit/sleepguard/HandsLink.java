package com.rabbit.sleepguard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;

/** Talks to the separate 兔酱帮手 app, which alone holds the accessibility service. */
final class HandsLink {
    interface Done { void finish(JSONArray results, JSONObject ui, String jpeg); }

    static final String PACKAGE = HandsStatus.PACKAGE;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile IHands hands;
    private static Context boundApp;
    private static String bindError = "";

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            bindError = "";
            hands = IHands.Stub.asInterface(binder);
        }
        @Override public void onServiceDisconnected(ComponentName name) { hands = null; }
        @Override public void onBindingDied(ComponentName name) {
            Context app = boundApp;
            if (app == null) return;
            disconnect(app);
            connect(app);
        }
        @Override public void onNullBinding(ComponentName name) {
            if (boundApp != null) disconnect(boundApp);
            bindError = "帮手未提供连接";
        }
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

    static synchronized void connect(Context context) {
        if (boundApp != null || !installed(context)) return;
        Context app = context.getApplicationContext();
        try {
            Intent intent = new Intent().setClassName(PACKAGE, PACKAGE + ".HandsService");
            if (app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE)) {
                boundApp = app;
                bindError = "";
            } else {
                bindError = "无法绑定帮手";
                release(app);
            }
        } catch (RuntimeException error) {
            bindError = "连接失败：" + error.getClass().getSimpleName();
            CrashLog.caught(context, "handsBind", error);
        }
    }

    private static void release(Context app) {
        try { app.unbindService(CONNECTION); } catch (IllegalArgumentException ignored) { }
    }

    static synchronized void disconnect(Context context) {
        if (boundApp == null) return;
        Context app = boundApp;
        boundApp = null;
        hands = null;
        release(app);
    }

    /** Linked and the helper's accessibility service is live right now. */
    static boolean ready() {
        IHands current = hands;
        if (current == null) return false;
        try {
            boolean connected = current.connected();
            bindError = "";
            return connected;
        } catch (Exception gone) {
            bindError = "帮手通信失败：" + gone.getClass().getSimpleName();
            return false;
        }
    }

    static String state(Context context, boolean ready) {
        if (!installed(context)) return "未安装兔酱帮手";
        String detail = HandsStatus.describe(HandsSettings.listed(context), hands != null && bindError.isEmpty(), ready);
        return detail + (bindError.isEmpty() ? "" : " · " + bindError);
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
