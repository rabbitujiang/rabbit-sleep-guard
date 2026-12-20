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

/** Opt-in, request-driven screenshots, independent of the sleep guard's network queue. */
public final class ScreenShareController {
    private final Context service;
    private final AccessibilityService bridge;
    private final ProjectionService projection;
    private final GuardPreferences preferences;
    private final SharedPreferences settings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private volatile boolean closed = false;
    private boolean busy = false;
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

    private boolean available() {
        PowerManager power = (PowerManager) service.getSystemService(Context.POWER_SERVICE);
        KeyguardManager keyguard = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
        return enabled()
                && power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }

    private void schedule() {
        if (!closed) {
            main.removeCallbacks(tick);
            main.postDelayed(tick, 3000);
        }
    }

    public void wake() {
        main.removeCallbacks(tick);
        main.post(tick);
    }

    private void poll() {
        if (closed) return;
        if (busy || !preferences.configured() || (projection == null && ProjectionService.running())) { schedule(); return; }
        // When disabled or locked, notify once on state change; do not repeatedly poll the network.
        boolean enabled = enabled();
        boolean ready = available();
        if (!ready && lastUnavailableReported && lastEnabled == enabled) { schedule(); return; }
        lastEnabled = enabled;
        busy = true;
        final long current = generation;
        network.execute(() -> {
            JSONObject result = exchange("/api/device/screen/poll", object("enabled", enabled, "available", ready));
            main.post(() -> {
                busy = false;
                if (closed) return;
                lastUnavailableReported = !ready && result.optBoolean("ok");
                JSONObject request = result.optJSONObject("request");
                if (request != null && current == generation && available()) {
                    if (projection != null && request.has("kind") && !imageOnly(request)) {
                        busy = true;
                        String kind = request.optString("kind");
                        if (!HandsLink.canAttempt(service) && !OperitLink.canAttempt(service) && !ShellOperator.ready()) failure(request.optString("id"), "accessibility_required_for_controls");
                        else if ("steps".equals(kind)) handsSteps(request, current);
                        else if ("action".equals(kind)) handsAction(request, current);
                        else failure(request.optString("id"), "unknown_kind");
                    } else if (projection != null) capture(request, current);
                    else if ("steps".equals(request.optString("kind"))) steps(request);
                    else if ("action".equals(request.optString("kind"))) perform(request);
                    else capture(request, current);
                }
                else if (request != null) failure(request.optString("id"), current != generation ? "share_restarted" : "screen_locked_or_off");
                else schedule();
            });
        });
    }

    /** Accessibility screenshot through 兔酱帮手 when the primary capture path fails; always reports back. */
    private void helperFrame(JSONObject request, long current, String why) {
        String id = request.optString("id");
        if (!HandsLink.canAttempt(service)) { failure(id, why + "; helper_unavailable"); return; }
        final boolean[] settled = {false};
        Runnable giveUp = () -> { if (!settled[0]) { settled[0] = true; HandsLink.cancel(); failure(id, why + "; helper_timeout"); } };
        main.postDelayed(giveUp, Math.max(1000L, Math.min(8000L, request.optLong("expires_at") - System.currentTimeMillis() - 1000L)));
        HandsLink.trySteps(service, new JSONArray(), true, (handled, results, ui, jpeg) -> {
            if (settled[0]) return;
            settled[0] = true;
            main.removeCallbacks(giveUp);
            if (closed) return;
            if (!handled || jpeg == null || jpeg.isEmpty()) { failure(id, why + "; helper_no_image"); return; }
            if (!valid(request, current)) { busy = false; schedule(); return; }
            Toast.makeText(service, viewerName(request.optString("viewer")) + "正在看这一张屏幕", Toast.LENGTH_LONG).show();
            JSONObject body = object("id", id, "data", jpeg);
            if (imageOnly(request)) {
                try {
                    body.put("done", true).put("results", new JSONArray()).put("ui", ui != null ? ui : object(
                            "elements", new JSONArray(), "note", "仅共享画面，不提供控件或代操作"));
                } catch (Exception ignored) { }
            }
            network.execute(() -> {
                if (valid(request, current)) exchange("/api/device/screen/result", body);
                main.post(() -> { busy = false; schedule(); });
            });
        });
    }
    private boolean lastUnavailableReported = false;
    private boolean lastEnabled = false;

    private static boolean imageOnly(JSONObject request) {
        JSONArray steps = request.optJSONArray("steps");
        return "steps".equals(request.optString("kind")) && steps != null
                && steps.length() == 0 && request.optBoolean("image");
    }

    private boolean valid(JSONObject request, long current) {
        return current == generation && available() && System.currentTimeMillis() < request.optLong("expires_at");
    }

    private void capture(JSONObject request, long current) {
        if (Build.VERSION.SDK_INT < 30) { schedule(); return; }
        busy = true;
        String id = request.optString("id");
        if (System.currentTimeMillis() >= request.optLong("expires_at")) { busy = false; schedule(); return; }
        try {
            if (projection != null) {
                projection.capture(frame -> {
                    if (frame != null) { uploadFrame(frame, request, current); return; }
                    // Shizuku screencap (or projection) gave nothing: fall back to 兔酱帮手's accessibility screenshot.
                    helperFrame(request, current, ProjectionService.shellMode() ? "shizuku_frame_unavailable" : "projection_frame_unavailable");
                });
                return;
            }
            bridge.takeScreenshot(Display.DEFAULT_DISPLAY, service.getMainExecutor(), new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    HardwareBuffer buffer = result.getHardwareBuffer();
                    Bitmap hardware = null;
                    Bitmap bitmap = null;
                    try {
                        if (!available() || current != generation) return;
                        hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (hardware == null) throw new IllegalStateException("empty_bitmap");
                        bitmap = hardware.copy(Bitmap.Config.ARGB_8888, false);
                        final Bitmap source = bitmap;
                        bitmap = null;
                        uploadFrame(source, request, current);
                    } catch (Exception error) {
                        failure(id, "screenshot_encode_failed");
                    } finally {
                        if (hardware != null) hardware.recycle();
                        if (bitmap != null) bitmap.recycle();
                        buffer.close();
                        if (current != generation || !available()) { busy = false; schedule(); }
                    }
                }
                @Override public void onFailure(int code) { failure(id, "android_screenshot_error_" + code); }
            });
        } catch (Exception error) { failure(id, "screenshot_permission_unavailable"); }
    }

    private void uploadFrame(Bitmap source, JSONObject request, long current) {
        if (!valid(request, current)) {
            source.recycle();
            busy = false;
            schedule();
            return;
        }
        Toast.makeText(service, viewerName(request.optString("viewer")) + "正在看这一张屏幕", Toast.LENGTH_LONG).show();
        network.execute(() -> {
            Bitmap scaled = null;
            String id = request.optString("id");
            try {
                int longest = Math.max(source.getWidth(), source.getHeight());
                scaled = Bitmap.createScaledBitmap(source, ProjectionFrame.dimension(source.getWidth(), longest),
                        ProjectionFrame.dimension(source.getHeight(), longest), true);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, bytes) || bytes.size() > 2100000)
                    throw new IllegalStateException("invalid_image");
                JSONObject body = object("id", id, "data", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
                if (imageOnly(request)) {
                    body.put("done", true).put("results", new JSONArray()).put("ui", object(
                            "width", scaled.getWidth(), "height", scaled.getHeight(),
                            "elements", new JSONArray(), "note", "仅共享画面，不提供控件或代操作"));
                }
                if (valid(request, current)) exchange("/api/device/screen/result", body);
            } catch (Exception error) {
                if (valid(request, current)) exchange("/api/device/screen/result",
                        object("id", id, "error", "screenshot_encode_failed"));
            } finally {
                if (scaled != null && scaled != source) scaled.recycle();
                source.recycle();
                main.post(() -> { busy = false; schedule(); });
            }
        });
    }

    private static String viewerName(String viewer) {
        return "codex".equals(viewer) ? "季恒远" : "claude".equals(viewer) ? "Claude" : "agy".equals(viewer) ? "阿行" : "伴侣";
    }

    /** Runs one requested tap / swipe / text / global action, then reports done or an error. */
    private void perform(JSONObject request) {
        busy = true;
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
        busy = true;
        String id = request.optString("id");
        if (Build.VERSION.SDK_INT < 30 || System.currentTimeMillis() >= request.optLong("expires_at")) { failure(id, "action_unavailable"); return; }
        JSONArray list = request.optJSONArray("steps");
        String who = viewerName(request.optString("viewer"));
        Toast.makeText(service, list != null && list.length() > 0 ? who + "正在帮你操作手机" : who + "正在读屏幕", Toast.LENGTH_SHORT).show();
        try {
            long current = generation;
            new PhoneOperator(bridge, main, () -> valid(request, current)).run(list, request.optBoolean("image"), (results, ui, jpeg) -> {
                if (closed) return;
                if (ui == null || !valid(request, current)) { busy = false; schedule(); return; }
                JSONObject body = object("id", id, "done", true, "results", results, "ui", ui);
                if (jpeg != null) { try { body.put("data", jpeg); } catch (Exception ignored) { } }
                network.execute(() -> {
                    if (valid(request, current)) exchange("/api/device/screen/result", body);
                    main.post(() -> { busy = false; schedule(); });
                });
            });
        } catch (Exception error) { failure(id, "steps_failed"); }
    }

    /** Projection mode: controls go to the separate 兔酱帮手 app. */
    private void handsSteps(JSONObject request, long current) {
        String id = request.optString("id");
        if (Build.VERSION.SDK_INT < 30 || System.currentTimeMillis() >= request.optLong("expires_at")) { failure(id, "action_unavailable"); return; }
        JSONArray list = request.optJSONArray("steps");
        String who = viewerName(request.optString("viewer"));
        Toast.makeText(service, list != null && list.length() > 0 ? who + "正在帮你操作手机" : who + "正在读屏幕", Toast.LENGTH_SHORT).show();
        operate(list, request.optBoolean("image"), request, current, (results, ui, jpeg) -> {
            if (closed) return;
            if (!valid(request, current)) { busy = false; schedule(); return; }
            if (ui == null) { String note = HandsLink.firstNote(results); failure(id, "hands: " + (note == null ? "no_result" : note)); return; }
            JSONObject body = object("id", id, "done", true, "results", results, "ui", ui);
            if (jpeg != null) { try { body.put("data", jpeg); } catch (Exception ignored) { } }
            network.execute(() -> {
                if (valid(request, current)) exchange("/api/device/screen/result", body);
                main.post(() -> { busy = false; schedule(); });
            });
        });
    }

    /** 兔酱帮手 first; then standalone Operit accessibility bridge; finally Shizuku shell fallback. */
    private void operate(JSONArray list, boolean image, JSONObject request, long current, HandsLink.Done done) {
        if (!valid(request, current)) { done.finish(new JSONArray(), null, null); return; }
        // The helper process may die before replying. Never leave polling busy indefinitely.
        class Reply implements HandsLink.Done, Runnable {
            boolean finished;
            @Override public void finish(JSONArray results, JSONObject ui, String jpeg) {
                if (finished) return;
                finished = true;
                main.removeCallbacks(this);
                done.finish(results, ui, jpeg);
            }
            @Override public void run() {
                if (closed || finished || current != generation) return;
                HandsLink.cancel();
                OperitLink.cancel();
                finish(new JSONArray().put(object("ok", false, "note", "帮手响应超时")), null, null);
            }
        }
        Reply reply = new Reply();
        main.postDelayed(reply, Math.max(1L, request.optLong("expires_at") - System.currentTimeMillis()));
        HandsLink.trySteps(service, list, image, (handled, results, ui, jpeg) -> {
            if (reply.finished) return;
            if (handled) {
                reply.finish(results, ui, jpeg);
                return;
            }
            OperitLink.trySteps(service, list, () -> !reply.finished && valid(request, current),
                    (operitHandled, operitResults, operitUi, ignoredJpeg) -> {
                        if (reply.finished) return;
                        if (operitHandled) {
                            attachProjectionFrame(image, operitResults, operitUi, reply);
                            return;
                        }
                        main.removeCallbacks(reply);
                        if (!ShellOperator.ready()) {
                            done.finish(new JSONArray().put(object("ok", false, "note", "无障碍插件未开启且 Shizuku 不可用")), null, null);
                            return;
                        }
                        runShellFallback(list, image, request, current, done);
                    });
        });
    }

    private void attachProjectionFrame(boolean image, JSONArray results, JSONObject ui, HandsLink.Done done) {
        if (!image || ui == null || projection == null) {
            done.finish(results, ui, null);
            return;
        }
        projection.capture(frame -> {
            String jpeg = null;
            if (frame != null) {
                try {
                    float ratio = Math.min(1f, 1000f / Math.max(frame.getWidth(), frame.getHeight()));
                    Bitmap scaled = Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(frame.getWidth() * ratio)),
                            Math.max(1, Math.round(frame.getHeight() * ratio)), true);
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    scaled.compress(Bitmap.CompressFormat.JPEG, 70, bytes);
                    jpeg = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
                    if (scaled != frame) scaled.recycle();
                } catch (Exception ignoredError) { }
                frame.recycle();
            }
            done.finish(results, ui, jpeg);
        });
    }

    private void runShellFallback(JSONArray list, boolean image, JSONObject request, long current, HandsLink.Done done) {
        new ShellOperator(service, () -> valid(request, current)).run(list,
                (results, ui, ignored) -> attachProjectionFrame(image, results, ui, done));
    }

    private void handsAction(JSONObject request, long current) {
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
        operate(new JSONArray().put(step), false, request, current, (results, ui, jpeg) -> {
            if (closed) return;
            if (!valid(request, current)) { busy = false; schedule(); return; }
            String note = HandsLink.firstNote(results);
            if (ui != null && note == null) done(id);
            else failure(id, "hands: " + (note == null ? "no_result" : note));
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
        if (closed) return;
        network.execute(() -> {
            exchange("/api/device/screen/result", object("id", id, "done", true));
            main.post(() -> { busy = false; schedule(); });
        });
    }

    private void failure(String id, String error) {
        if (closed) return;
        network.execute(() -> {
            exchange("/api/device/screen/result", object("id", id, "error", error));
            main.post(() -> { busy = false; schedule(); });
        });
    }

    private JSONObject exchange(String path, JSONObject body) {
        HttpURLConnection connection = null;
        try {
            if (!preferences.configured()) return new JSONObject();
            connection = (HttpURLConnection) new URL(preferences.serverUrl() + path).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(2500); connection.setReadTimeout(5000);
            connection.setRequestProperty("Authorization", "Bearer " + preferences.deviceToken());
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            if (connection.getResponseCode() != 200) return new JSONObject();
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] part = new byte[4096]; int count;
                while ((count = in.read(part)) != -1) { out.write(part, 0, count); if (out.size() > 65536) return new JSONObject(); }
                return new JSONObject(out.toString("UTF-8"));
            }
        } catch (Exception ignored) { return new JSONObject(); }
        finally { if (connection != null) connection.disconnect(); }
    }

    private static JSONObject object(Object... values) {
        JSONObject json = new JSONObject();
        try { for (int i = 0; i < values.length; i += 2) json.put((String) values[i], values[i+1]); }
        catch (Exception ignored) { }
        return json;
    }

    public void close() {
        closed = true; generation++;
        if (projection != null) {
            HandsLink.cancel();
            OperitLink.cancel();
        }
        main.removeCallbacks(tick);
        if (projection == null) {
            settings.unregisterOnSharedPreferenceChangeListener(listener);
            GuardNotification.screenSharing(service, false);
        } else {
            network.execute(() -> {
                if (!ProjectionService.running() && !preferences.screenSharing()) {
                    exchange("/api/device/screen/poll", object("enabled", false, "available", false));
                }
            });
        }
        network.shutdown();
    }
}
