package com.rabbit.sleepguard.hands;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import com.rabbit.sleepguard.IHands;
import com.rabbit.sleepguard.IHandsCallback;
import com.rabbit.sleepguard.PhoneOperator;
import org.json.JSONArray;
import org.json.JSONObject;

/** Binder for 兔酱. Runs one PhoneOperator batch at a time on the main thread. */
public final class HandsService extends Service {
    // Binder strings are UTF-16. Leave headroom for parcel metadata and other transactions.
    private static final int MAX_REPLY_CHARS = 380_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile long generation;

    static void cancelAll() { generation++; }

    private final IHands.Stub binder = new IHands.Stub() {
        @Override public boolean connected() {
            check();
            return HandsAccessibilityService.instance != null;
        }

        @Override public void steps(String stepsJson, boolean image, IHandsCallback callback) {
            check();
            MAIN.post(() -> run(stepsJson, image, callback));
        }

        @Override public void cancel() {
            check();
            cancelAll();
        }
    };

    private void check() {
        int caller = Binder.getCallingUid();
        if (caller == Process.myUid()) return;
        if (getPackageManager().checkSignatures(caller, Process.myUid()) != PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("only 兔酱 may use 兔酱帮手");
    }

    private static void run(String stepsJson, boolean image, IHandsCallback callback) {
        HandsAccessibilityService service = HandsAccessibilityService.instance;
        long mine = ++generation;
        if (service == null) { reply(callback, failure("兔酱帮手的无障碍没开"), null, null); return; }
        JSONArray steps;
        try { steps = new JSONArray(stepsJson == null ? "[]" : stepsJson); }
        catch (Exception bad) { reply(callback, failure("步骤格式不对"), null, null); return; }
        try {
            new PhoneOperator(service, MAIN, () -> generation == mine && HandsAccessibilityService.instance == service)
                    .run(steps, image, (results, ui, jpeg) -> reply(callback, results,
                            ui == null ? null : ui.toString(),
                            jpeg));
        } catch (RuntimeException error) {
            reply(callback, failure("出错：" + error.getClass().getSimpleName()), null, null);
        }
    }

    private static JSONArray failure(String note) {
        JSONArray results = new JSONArray();
        try { results.put(new JSONObject().put("ok", false).put("note", note)); } catch (Exception ignored) { }
        return results;
    }

    private static void reply(IHandsCallback callback, JSONArray results, String ui, String jpeg) {
        String summary = results.toString();
        int used = summary.length() + (ui == null ? 0 : ui.length());
        if (jpeg != null && used + jpeg.length() > MAX_REPLY_CHARS) jpeg = null;
        if (used > MAX_REPLY_CHARS) {
            summary = failure("界面信息过大，请重新读屏").toString();
            ui = null;
        }
        try { callback.finish(summary, ui, jpeg); }
        catch (RemoteException | RuntimeException gone) { /* 兔酱 went away; nothing to report to. */ }
    }

    @Override public IBinder onBind(Intent intent) { return binder; }
}
