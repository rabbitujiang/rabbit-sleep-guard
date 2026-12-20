package com.rabbit.sleepguard;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Opt-in, request-driven screenshots, independent of the sleep guard's network queue. */
public final class ScreenShareController {
    private final Context service;
    private final AccessibilityService bridge;
    private final ProjectionService projection;
    private final GuardPreferences preferences;
    private final SharedPreferences settings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final ScheduledExecutorService HTTP_TIMEOUT = Executors.newSingleThreadScheduledExecutor();
    private static final ExecutorService ENCODER = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private volatile boolean closed = false;
    // The main looper owns the request from poll through the final HTTP acknowledgement.
    private boolean polling;
    private volatile boolean reporting;
    private volatile JSONObject active;
    private long lastPausedHeartbeat;
    private String lastState = "";
    private String lastResult = "";
    private final ExecutorService progress = Executors.newSingleThreadExecutor();
    private final Runnable deadline = () -> {
        if (active != null && !reporting) failure(active.optString("id"), "device_callback_timeout");
    };
    private final Runnable busyTick = new Runnable() {
        @Override public void run() {
            if (closed || active == null) return;
            String reason = state();
            boolean enabled = !"share_stopped".equals(reason);
            boolean ready = "ready".equals(reason);
            if (projection != null) projection.keepAliveTick(!"screen_off".equals(reason));
            progress.execute(() -> exchange("/api/device/screen/poll",
                    object("enabled", enabled, "available", ready, "reason", reason, "idle", false)));
            if (!closed && active != null) main.postDelayed(this, 4000);
        }
    };
    private volatile long generation = 0;
    private final Runnable tick = this::poll;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = this::preferenceChanged;

    private void preferenceChanged(SharedPreferences prefs, String key) {
        if (projection != null) return;
        if ("screen_share_enabled".equals(key)) {
            if (closed) return;
            generation++;
            GuardNotification.screenSharing(service, preferences.screenSharing());
            main.removeCallbacks(tick);
            main.post(tick);
        }
    }

    ScreenShareController(AccessibilityService service, GuardPreferences preferences) {
        this(service, preferences, service, null);
    }

    ScreenShareController(ProjectionService service, GuardPreferences preferences) {
        this(service, preferences, null, service);
    }

    private ScreenShareController(Context service, GuardPreferences preferences,
                                  AccessibilityService bridge, ProjectionService projection) {
        this.bridge = bridge;
        this.projection = projection;
        this.service = service;
        this.preferences = preferences;
        settings = service.getSharedPreferences("rabbit_sleep_guard", Context.MODE_PRIVATE);
        if (projection == null) {
            settings.registerOnSharedPreferenceChangeListener(listener);
            GuardNotification.screenSharing(service, preferences.screenSharing());
        }
        main.post(tick);
    }

    private boolean enabled() {
        return !closed && Build.VERSION.SDK_INT >= 30 && (projection != null
                ? ProjectionService.running() : preferences.screenSharing() && !ProjectionService.running());
    }

    private String state() {
        if (!enabled()) return "share_stopped";
        try {
            PowerManager power = service.getSystemService(PowerManager.class);
            KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
            if (power == null || keyguard == null) return "state_unknown";
            if (!power.isInteractive()) return "screen_off";
            if (keyguard.isKeyguardLocked()) return "keyguard_locked";
            return "ready";
        } catch (RuntimeException unavailable) { return "state_unknown"; }
    }

    String detail() {
        String status;
        switch (state()) {
            case "ready": status = "亮屏已解锁"; break;
            case "screen_off": status = "系统报告熄屏"; break;
            case "keyguard_locked": status = "系统报告锁屏"; break;
            default: status = "屏幕状态不可用"; break;
        }
        return status + (lastResult.isEmpty() ? "" : " · " + lastResult);
    }

    private void schedule() {
        if (!closed) {
            main.removeCallbacks(tick);
            main.postDelayed(tick, 3000);
        }
    }

    void screenChanged(boolean off) {
        if (closed) return;
        if (off) {
            generation++; // A later unlock must not revive a frame captured before the lock.
            if (active != null) failure(active.optString("id"), "screen_off");
        }
        wake();
    }

    public void wake() {
        main.removeCallbacks(tick);
        main.post(tick);
    }

    private void poll() {
        if (closed || polling || active != null) return;
        if (!preferences.configured() || (projection == null && ProjectionService.running())) { schedule(); return; }
        String reason = state();
        boolean enabled = !"share_stopped".equals(reason);
        boolean ready = "ready".equals(reason);
        if (projection != null) projection.keepAliveTick(!"screen_off".equals(reason));
        // Check locally every tick even when paused. Keep the server's 15s lease distinguishable
        // from a lost connection; never advertise availability while locked.
        if (!ready && reason.equals(lastState)
                && (!enabled || SystemClock.elapsedRealtime() - lastPausedHeartbeat < 9000)) {
            schedule();
            return;
        }
        polling = true;
        long current = generation;
        network.execute(() -> {
            JSONObject result = exchange("/api/device/screen/poll",
                    object("enabled", enabled, "available", ready, "reason", reason, "idle", true));
            main.post(() -> {
                polling = false;
                if (result.optBoolean("ok")) {
                    lastState = reason;
                    if ("心跳未确认".equals(lastResult)) lastResult = "";
                    if (!ready) lastPausedHeartbeat = SystemClock.elapsedRealtime();
                } else {
                    lastState = "";
                    lastResult = "心跳未确认";
                }
                JSONObject request = result.optJSONObject("request");
                if (request == null) { next(); return; }
                // A stop can race with the response. Even then, answer the claimed ID.
                active = request;
                String id = request.optString("id");
                String error = invalid(request, current);
                if (error != null) { failure(id, error); return; }
                long remaining = request.optLong("expires_at") - System.currentTimeMillis();
                long budget = "steps".equals(request.optString("kind")) && !imageOnly(request) ? 40000 : 16000;
                main.removeCallbacks(busyTick);
                main.postDelayed(busyTick, 3500);
                main.postDelayed(deadline, Math.max(1, Math.min(budget, remaining - 2500)));
                try {
                    String kind = request.optString("kind");
                    if (!request.has("kind") || imageOnly(request)) capture(request, current, null);
                    else if (projection != null) {
                        if (!OperitLink.canAttempt(service) && !ShellOperator.ready()) failure(id, "accessibility_required_for_controls");
                        else if ("steps".equals(kind)) controlSteps(request, current);
                        else if ("action".equals(kind)) controlAction(request, current);
                        else failure(id, "unknown_kind");
                    } else if ("steps".equals(kind)) steps(request);
                    else if ("action".equals(kind)) perform(request);
                    else failure(id, "unknown_kind");
                } catch (RuntimeException failed) { failure(id, "request_dispatch_failed"); }
            });
        });
    }

    private static boolean imageOnly(JSONObject request) {
        JSONArray steps = request.optJSONArray("steps");
        return "steps".equals(request.optString("kind")) && steps != null
                && steps.length() == 0 && request.optBoolean("image");
    }

    private String invalid(JSONObject request, long current) {
        if (closed) return "share_stopped";
        if (current != generation) return "share_restarted";
        if (System.currentTimeMillis() >= request.optLong("expires_at")) return "request_expired";
        String reason = state();
        return "ready".equals(reason) ? null : reason;
    }

    private boolean valid(JSONObject request, long current) {
        return active == request && !reporting && invalid(request, current) == null;
    }

    private void capture(JSONObject request, long current, JSONObject stepsResult) {
        String id = request.optString("id");
        if (active != request || reporting) return;
        String error = invalid(request, current);
        if (error != null) { failure(id, error); return; }
        boolean useAccess = projection != null && ProjectionService.shellMode() && ProjectionService.preferAccess(service);
        String mode = projection == null ? "android" : !ProjectionService.shellMode() ? "projection" : useAccess ? "access" : "shizuku";
        lastResult = ("access".equals(mode) ? "Access" : "shizuku".equals(mode) ? "Shizuku 备份" : mode) + " 取帧中";
        // Diagnostic only. Never serialize the actual frame behind this optional acknowledgement.
        progress.execute(() -> exchange("/api/device/screen/result", object("id", id, "stage", mode + "_capture")));
        try {
            if (projection != null) {
                projection.capture((frame, why) -> {
                    if (frame == null) { failure(id, why); return; }
                    uploadFrame(frame, request, current, stepsResult);
                });
                return;
            }
            bridge.takeScreenshot(Display.DEFAULT_DISPLAY, service.getMainExecutor(), new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                        Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (hardware == null) throw new IllegalStateException("empty_bitmap");
                        try {
                            uploadFrame(hardware.copy(Bitmap.Config.ARGB_8888, false), request, current, stepsResult);
                        } finally { hardware.recycle(); }
                    } catch (Exception error) { failure(id, "screenshot_encode_failed"); }
                }
                @Override public void onFailure(int code) { failure(id, "android_screenshot_error_" + code); }
            });
        } catch (Exception failed) { failure(id, "screenshot_permission_unavailable"); }
    }

    private void uploadFrame(Bitmap source, JSONObject request, long current, JSONObject stepsResult) {
        String id = request.optString("id");
        if (source == null) { failure(id, "empty_bitmap"); return; }
        if (active != request || reporting) { source.recycle(); return; }
        String error = invalid(request, current);
        if (error != null) { source.recycle(); failure(id, error); return; }
        try {
            Toast.makeText(service, viewerName(request.optString("viewer")) + "正在看这一张屏幕", Toast.LENGTH_LONG).show();
        } catch (RuntimeException failed) { source.recycle(); failure(id, "screen_notice_failed"); return; }
        lastResult = "正在编码";
        ENCODER.execute(() -> {
            Bitmap scaled = null;
            try {
                int longest = Math.max(source.getWidth(), source.getHeight());
                scaled = Bitmap.createScaledBitmap(source, ProjectionFrame.dimension(source.getWidth(), longest),
                        ProjectionFrame.dimension(source.getHeight(), longest), true);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, bytes) || bytes.size() > 2100000)
                    throw new IllegalStateException("invalid_image");
                JSONObject body = stepsResult == null ? object("id", id) : stepsResult;
                body.put("data", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
                if (imageOnly(request)) {
                    body.put("done", true).put("results", new JSONArray()).put("ui", object(
                            "width", scaled.getWidth(), "height", scaled.getHeight(),
                            "elements", new JSONArray(), "note", "仅共享画面，不提供控件或代操作"));
                }
                main.post(() -> respond(id, body, current));
            } catch (Exception | OutOfMemoryError failed) {
                main.post(() -> failure(id, "screenshot_encode_failed"));
            } finally {
                if (scaled != null && scaled != source) scaled.recycle();
                source.recycle();
            }
        });
    }

    private static String viewerName(String viewer) {
        return "codex".equals(viewer) ? "季恒远" : "claude".equals(viewer) ? "Claude" : "agy".equals(viewer) ? "阿行" : "伴侣";
    }

    /** Runs one requested tap / swipe / text / global action, then reports done or an error. */
    private void perform(JSONObject request) {
        String id = request.optString("id");
        JSONObject action = request.optJSONObject("action");
        if (action == null || Build.VERSION.SDK_INT < 30 || System.currentTimeMillis() >= request.optLong("expires_at")) { failure(id, "action_unavailable"); return; }
        String type = action.optString("type");
        Toast.makeText(service, viewerName(request.optString("viewer")) + "正在帮你操作手机", Toast.LENGTH_SHORT).show();
        try {
            switch (type) {
                case "back": globalAction(id, AccessibilityService.GLOBAL_ACTION_BACK); return;
                case "home": globalAction(id, AccessibilityService.GLOBAL_ACTION_HOME); return;
                case "recents": globalAction(id, AccessibilityService.GLOBAL_ACTION_RECENTS); return;
                case "type_text": typeText(id, action.optString("text")); return;
                default: break;
            }
            Rect bounds = ((WindowManager) service.getSystemService(Context.WINDOW_SERVICE)).getMaximumWindowMetrics().getBounds();
            float x = (float) action.optDouble("x") * bounds.width(), y = (float) action.optDouble("y") * bounds.height();
            Path path = new Path();
            path.moveTo(x, y);
            long duration;
            if ("tap".equals(type)) duration = 60;
            else if ("long_press".equals(type)) duration = 800;
            else if ("swipe".equals(type)) {
                path.lineTo((float) action.optDouble("to_x") * bounds.width(), (float) action.optDouble("to_y") * bounds.height());
                duration = Math.max(80, Math.min(3000, action.optLong("duration_ms", 300)));
            } else { failure(id, "unknown_action"); return; }
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
            boolean sent = bridge.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription g) { done(id); }
                @Override public void onCancelled(GestureDescription g) { failure(id, "gesture_cancelled"); }
            }, main);
            if (!sent) failure(id, "gesture_not_dispatched");
        } catch (Exception error) { failure(id, "action_failed"); }
    }

    /** Several steps, then one read of the screen (Poki-style look/do). */
    private void steps(JSONObject request) {
        String id = request.optString("id");
        if (Build.VERSION.SDK_INT < 30 || System.currentTimeMillis() >= request.optLong("expires_at")) { failure(id, "action_unavailable"); return; }
        JSONArray list = request.optJSONArray("steps");
        String who = viewerName(request.optString("viewer"));
        Toast.makeText(service, list != null && list.length() > 0 ? who + "正在帮你操作手机" : who + "正在读屏幕", Toast.LENGTH_SHORT).show();
        try {
            long current = generation;
            new PhoneOperator(bridge, main, () -> valid(request, current)).run(list, request.optBoolean("image"), (results, ui, jpeg) -> {
                if (ui == null) { failure(id, "steps_failed"); return; }
                JSONObject body = object("id", id, "done", true, "results", results, "ui", ui);
                if (jpeg != null) { try { body.put("data", jpeg); } catch (Exception ignored) { } }
                else if (request.optBoolean("image")) { failure(id, "android_frame_unavailable"); return; }
                respond(id, body, current);
            });
        } catch (Exception error) { failure(id, "steps_failed"); }
    }

    /** Operit and shell return controls only. Every requested image uses the same capture path. */
    private void controlSteps(JSONObject request, long current) {
        String id = request.optString("id");
        JSONArray list = request.optJSONArray("steps");
        String who = viewerName(request.optString("viewer"));
        Toast.makeText(service, list != null && list.length() > 0 ? who + "正在帮你操作手机" : who + "正在读屏幕", Toast.LENGTH_SHORT).show();
        operate(list, request, current, (results, ui, ignored) -> {
            if (ui == null) { failure(id, "controls_unavailable"); return; }
            JSONObject body = object("id", id, "done", true, "results", results, "ui", ui);
            if (request.optBoolean("image")) capture(request, current, body);
            else respond(id, body, current);
        });
    }

    private void operate(JSONArray list, JSONObject request, long current, HandsLink.Done done) {
        String id = request.optString("id");
        OperitLink.trySteps(service, list, () -> valid(request, current),
                (handled, results, ui, ignored) -> {
                    if (active != request || reporting) return;
                    String error = invalid(request, current);
                    if (error != null) { failure(id, error); return; }
                    if (handled) { done.finish(results, ui, null); return; }
                    if (!ShellOperator.ready()) { failure(id, "controls_unavailable"); return; }
                    try {
                        new ShellOperator(service, () -> valid(request, current)).run(list, done);
                    } catch (RuntimeException failed) { failure(id, "shell_controls_failed"); }
                });
    }

    private void controlAction(JSONObject request, long current) {
        String id = request.optString("id");
        JSONObject action = request.optJSONObject("action");
        if (action == null || Build.VERSION.SDK_INT < 30 || System.currentTimeMillis() >= request.optLong("expires_at")) { failure(id, "action_unavailable"); return; }
        JSONObject step = new JSONObject();
        try {
            String type = action.optString("type");
            switch (type) {
                case "back": case "home": case "recents": step.put("type", "key").put("key", type); break;
                case "type_text": step.put("type", "type").put("text", action.optString("text")); break;
                case "tap": case "long_press": case "swipe":
                    step.put("type", type).put("x", action.optDouble("x")).put("y", action.optDouble("y"));
                    if ("swipe".equals(type)) step.put("to_x", action.optDouble("to_x")).put("to_y", action.optDouble("to_y"))
                            .put("duration_ms", action.optLong("duration_ms", 300));
                    break;
                default: failure(id, "unknown_action"); return;
            }
        } catch (Exception bad) { failure(id, "action_failed"); return; }
        Toast.makeText(service, viewerName(request.optString("viewer")) + "正在帮你操作手机", Toast.LENGTH_SHORT).show();
        operate(new JSONArray().put(step), request, current, (results, ui, jpeg) -> {
            String error = invalid(request, current);
            if (error != null) { failure(id, error); return; }
            String note = HandsLink.firstNote(results);
            if (ui != null && note == null) done(id);
            else failure(id, "controls: " + (note == null ? "no_result" : note));
        });
    }

    private void globalAction(String id, int action) {
        if (bridge.performGlobalAction(action)) done(id); else failure(id, "global_action_failed");
    }

    private void typeText(String id, String text) {
        AccessibilityNodeInfo node = bridge.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (node == null) { failure(id, "no_focused_input"); return; }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok) done(id); else failure(id, "set_text_failed");
    }

    private void done(String id) {
        respond(id, object("id", id, "done", true), generation);
    }

    private void failure(String id, String error) {
        respond(id, object("id", id, "error", error), generation);
    }

    private void respond(String id, JSONObject body, long current) {
        JSONObject request = active;
        if (request == null || !request.optString("id").equals(id) || reporting) return;
        reporting = true;
        main.removeCallbacks(deadline);
        main.removeCallbacks(busyTick);
        lastResult = "回报中";
        network.execute(() -> {
            String error = body.has("error") ? body.optString("error") : invalid(request, current);
            JSONObject result = exchange("/api/device/screen/result",
                    error == null ? body : object("id", id, "error", error));
            // A rejected or interrupted large POST is not success. Retry only a small error,
            // never the image or an action. The server accepts one terminal outcome per ID.
            if (!result.optBoolean("ok") && !"request_expired".equals(result.optString("error"))) {
                if (error == null) error = "upload_" + result.optString("error", "unconfirmed");
                result = exchange("/api/device/screen/result", object("id", id, "error", error));
            }
            final String summary = !result.optBoolean("ok") ? "回报未确认：" + result.optString("error", "network")
                    : error != null ? error : body.has("data") ? "图片已送达" : "操作已回报";
            main.post(() -> {
                lastResult = summary;
                active = null;
                reporting = false;
                next();
            });
        });
    }

    private void next() {
        if (!closed) { schedule(); return; }
        // Drain an in-flight poll or reply before notifying stop and shutting down.
        if (projection != null) network.execute(() -> {
            if (!ProjectionService.running() && !preferences.screenSharing())
                exchange("/api/device/screen/poll", object("enabled", false, "available", false));
        });
        progress.shutdown();
        network.shutdown();
    }

    private JSONObject exchange(String path, JSONObject body) {
        HttpURLConnection connection = null;
        ScheduledFuture<?> cutoff = null;
        try {
            if (!preferences.configured()) return new JSONObject();
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            boolean largePayload = bytes.length > 4096;
            connection = (HttpURLConnection) new URL(preferences.serverUrl() + path).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(largePayload ? 4000 : 2500);
            connection.setReadTimeout(largePayload ? 9000 : 3500);
            connection.setRequestProperty("Authorization", "Bearer " + preferences.deviceToken());
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(bytes.length);
            // Connect/read timeouts do not cover a blocked JPEG write. Allow more headroom for cellular image uploads.
            cutoff = HTTP_TIMEOUT.schedule(connection::disconnect, largePayload ? 12000 : 4500, TimeUnit.MILLISECONDS);
            try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            int status = connection.getResponseCode();
            if (status != 200 && status != 422) return object("error", "http_" + status);
            try (InputStream in = status == 200 ? connection.getInputStream() : connection.getErrorStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] part = new byte[4096]; int count;
                while ((count = in.read(part)) != -1) { out.write(part, 0, count); if (out.size() > 65536) return new JSONObject(); }
                return new JSONObject(out.toString("UTF-8"));
            }
        } catch (Exception | OutOfMemoryError failed) { return object("error", "network"); }
        finally {
            if (cutoff != null) cutoff.cancel(false);
            if (connection != null) connection.disconnect();
        }
    }

    private static JSONObject object(Object... values) {
        JSONObject json = new JSONObject();
        try { for (int i = 0; i < values.length; i += 2) json.put((String) values[i], values[i+1]); }
        catch (Exception ignored) { }
        return json;
    }

    public void close() {
        if (closed) return;
        closed = true;
        generation++;
        main.removeCallbacks(tick);
        main.removeCallbacks(busyTick);
        if (projection == null) {
            settings.unregisterOnSharedPreferenceChangeListener(listener);
            GuardNotification.screenSharing(service, false);
        } else OperitLink.cancel();
        if (active != null) failure(active.optString("id"), "share_stopped");
        else if (!polling) next();
    }
}
