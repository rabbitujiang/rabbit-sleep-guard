package com.rabbit.sleepguard;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.util.Base64;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs a list of steps one after another (stops at the first failure), then reads the screen once:
 * a numbered-ready element list from the accessibility tree, plus a small screenshot when asked.
 * Modeled on Poki's look/do: one call, many steps, one read at the end.
 */
public final class PhoneOperator {
    public interface WindowHint { String windowFor(String pkg, int id); }
    public interface Done { void finish(JSONArray results, JSONObject ui, String jpeg); }

    private static final int MAX_ELEMENTS = 300;
    private final AccessibilityService service;
    private final Handler main;
    private final java.util.function.BooleanSupplier allowed;
    private final Rect screen;
    private JSONArray steps;
    private boolean image;
    private Done done;
    private final JSONArray results = new JSONArray();

    public PhoneOperator(AccessibilityService service, Handler main, java.util.function.BooleanSupplier allowed) {
        this.allowed = allowed;
        this.service = service;
        this.main = main;
        screen = ((WindowManager) service.getSystemService(Context.WINDOW_SERVICE)).getMaximumWindowMetrics().getBounds();
    }

    public void run(JSONArray steps, boolean image, Done done) {
        this.steps = steps == null ? new JSONArray() : steps;
        this.image = image;
        this.done = done;
        next(0);
    }

    // A new projection consent is view-only. Do not resume a previous control batch.
    private void later(Runnable task, long delay) {
        main.postDelayed(() -> {
            if (allowed.getAsBoolean()) task.run();
            else done.finish(results, null, null);
        }, delay);
    }

    private void next(int index) {
        if (index >= steps.length()) { later(this::read, steps.length() == 0 ? 0 : 500); return; }
        JSONObject step = steps.optJSONObject(index);
        if (step == null) { fail("步骤为空"); return; }
        try { perform(step, index); }
        catch (Exception error) { fail("出错：" + error.getClass().getSimpleName()); }
    }

    private void ok(int index, String note, long settleMs) {
        results.put(result(true, note));
        later(() -> next(index + 1), settleMs);
    }

    private void fail(String note) {
        results.put(result(false, note));
        later(this::read, 400);
    }

    private static JSONObject result(boolean ok, String note) {
        JSONObject r = new JSONObject();
        try { r.put("ok", ok); if (note != null) r.put("note", note); } catch (Exception ignored) { }
        return r;
    }

    private float px(JSONObject s, String key) { return (float) s.optDouble(key) * screen.width(); }
    private float py(JSONObject s, String key) { return (float) s.optDouble(key) * screen.height(); }

    private void perform(JSONObject s, int index) {
        if (s.has("view_id")) {
            AccessibilityNodeInfo target = resolveRef(s);
            if (target == null) { fail("控件已变化，请重新读屏后再操作"); return; }
            if ("type".equals(s.optString("type"))) {
                List<AccessibilityNodeInfo> fields = new ArrayList<>();
                collectEditable(target, fields, 0);
                AccessibilityNodeInfo input = pickField(fields, s);
                if (input == null && fields.size() == 1) input = fields.get(0);
                if (input == null) { fail("目标内没有唯一可用的输入框"); return; }
                input.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                writeInput(input, s, index);
                return;
            }
        }
        switch (s.optString("type")) {
            case "tap": gesture(px(s, "x"), py(s, "y"), px(s, "x"), py(s, "y"), 60, () -> ok(index, null, 450)); return;
            case "long_press": gesture(px(s, "x"), py(s, "y"), px(s, "x"), py(s, "y"), 800, () -> ok(index, null, 500)); return;
            case "swipe": gesture(px(s, "x"), py(s, "y"), px(s, "to_x"), py(s, "to_y"), Math.max(80, Math.min(3000, s.optLong("duration_ms", 300))), () -> ok(index, null, 650)); return;
            case "wait": ok(index, null, Math.max(0, Math.min(5000, s.optLong("ms")))); return;
            case "key": key(s.optString("key"), index); return;
            case "launch": launch(s.optString("app"), index); return;
            case "tap_text": tapText(s.optString("text"), index, System.currentTimeMillis() + 4000); return;
            case "scroll_to": scrollTo(s, index, 0, null); return;
            case "type":
                if (s.has("x") && s.has("y")) gesture(px(s, "x"), py(s, "y"), px(s, "x"), py(s, "y"), 60, () -> later(() -> type(s, index), 450));
                else type(s, index);
                return;
            default: fail("不认识的动作");
        }
    }

    private void gesture(float x1, float y1, float x2, float y2, long ms, Runnable after) {
        Path path = new Path();
        path.moveTo(clampX(x1), clampY(y1));
        if (x1 != x2 || y1 != y2) path.lineTo(clampX(x2), clampY(y2));
        GestureDescription g = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(path, 0, ms)).build();
        boolean sent = service.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { after.run(); }
            @Override public void onCancelled(GestureDescription d) { fail("手势被系统取消"); }
        }, main);
        if (!sent) fail("手势没发出去");
    }
    private float clampX(float v) { return Math.max(1, Math.min(screen.width() - 2, v)); }
    private float clampY(float v) { return Math.max(1, Math.min(screen.height() - 2, v)); }

    private void key(String key, int index) {
        int action;
        switch (key) {
            case "back": action = AccessibilityService.GLOBAL_ACTION_BACK; break;
            case "home": action = AccessibilityService.GLOBAL_ACTION_HOME; break;
            case "recents": action = AccessibilityService.GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS; break;
            case "enter": {
                AccessibilityNodeInfo input = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (input != null && input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) ok(index, null, 600);
                else fail("没有聚焦的输入框可以回车");
                return;
            }
            default: fail("不认识的按键"); return;
        }
        if (service.performGlobalAction(action)) ok(index, null, 700); else fail("系统没接受这个按键");
    }

    private void launch(String app, int index) {
        PackageManager pm = service.getPackageManager();
        Intent intent = null;
        String name = app;
        if (app.contains(".")) intent = pm.getLaunchIntentForPackage(app);
        if (intent == null) {
            Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(query, 0);
            ResolveInfo partial = null;
            String wanted = app.toLowerCase(Locale.ROOT);
            for (ResolveInfo info : apps) {
                String label = String.valueOf(info.loadLabel(pm)).trim();
                if (label.equalsIgnoreCase(app)) { partial = info; break; }
                if (partial == null && label.toLowerCase(Locale.ROOT).contains(wanted)) partial = info;
            }
            if (partial != null) {
                name = String.valueOf(partial.loadLabel(pm));
                intent = pm.getLaunchIntentForPackage(partial.activityInfo.packageName);
            }
        }
        if (intent == null) { fail("手机上没找到叫「" + app + "」的应用"); return; }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try { service.startActivity(intent); ok(index, "已打开 " + name, 1500); }
        catch (Exception error) { fail("系统不让打开 " + name); }
    }

    private void tapText(String text, int index, long deadline) {
        AccessibilityNodeInfo node = findText(text, false);
        if (node == null) {
            if (System.currentTimeMillis() < deadline) { later(() -> tapText(text, index, deadline), 500); return; }
            fail("屏幕上没找到「" + text + "」");
            return;
        }
        AccessibilityNodeInfo target = node;
        while (target != null && !target.isClickable()) target = target.getParent();
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { ok(index, null, 500); return; }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60, () -> ok(index, "按坐标点的", 500));
    }

    private void scrollTo(JSONObject s, int index, int swipes, String lastSignature) {
        String text = s.optString("text");
        if (findText(text, true) != null) { ok(index, swipes == 0 ? "本来就在屏幕上" : "翻了 " + swipes + " 下找到了", 300); return; }
        String signature = signature();
        if (lastSignature != null && signature.equals(lastSignature)) { fail("翻到头了也没找到「" + text + "」"); return; }
        if (swipes >= s.optInt("max", 6)) { fail("翻了 " + swipes + " 下还没找到「" + text + "」"); return; }
        String dir = s.optString("direction", "down");
        float cx = screen.width() / 2f, cy = screen.height() / 2f, dy = screen.height() * 0.3f, dx = screen.width() * 0.3f;
        float x1 = cx, y1 = cy, x2 = cx, y2 = cy;
        if ("down".equals(dir)) { y1 = cy + dy; y2 = cy - dy; }
        else if ("up".equals(dir)) { y1 = cy - dy; y2 = cy + dy; }
        else if ("right".equals(dir)) { x1 = cx + dx; x2 = cx - dx; }
        else { x1 = cx - dx; x2 = cx + dx; }
        gesture(x1, y1, x2, y2, 300, () -> later(() -> scrollTo(s, index, swipes + 1, signature), 600));
    }

    // A numbered reference must still identify the same visible control under the old point.
    private AccessibilityNodeInfo resolveRef(JSONObject s) {
        String id = s.optString("view_id");
        if (id.isEmpty() || !s.has("x") || !s.has("y")) return null;
        AccessibilityNodeInfo hit = null;
        for (AccessibilityNodeInfo root : roots()) {
            for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByViewId(id)) {
                if (!node.isVisibleToUser() || !node.isEnabled() || !contains(node, s)) continue;
                if (hit != null && !hit.equals(node)) return null;
                hit = node;
            }
        }
        return hit;
    }

    private boolean contains(AccessibilityNodeInfo node, JSONObject s) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        return r.contains((int) px(s, "x"), (int) py(s, "y"));
    }

    private AccessibilityNodeInfo pickField(List<AccessibilityNodeInfo> fields, JSONObject s) {
        AccessibilityNodeInfo match = null;
        for (AccessibilityNodeInfo node : fields) {
            if (!contains(node, s)) continue;
            if (match != null && !match.equals(node)) return null;
            match = node;
        }
        return match;
    }

    private void type(JSONObject s, int index) {
        boolean pointed = s.has("x") && s.has("y");
        AccessibilityNodeInfo input = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (input == null || !input.isEditable() || !input.isVisibleToUser() || !input.isEnabled()
                || (pointed && !contains(input, s))) {
            List<AccessibilityNodeInfo> fields = new ArrayList<>();
            for (AccessibilityNodeInfo root : roots()) collectEditable(root, fields, 0);
            input = pointed ? pickField(fields, s) : fields.size() == 1 ? fields.get(0) : null;
            if (input == null && pointed && fields.isEmpty()) { pasteAt(s, index); return; }
        }
        if (input == null) { fail("没找到唯一的输入框，请重新读屏指定输入框"); return; }
        writeInput(input, s, index);
    }

    private void writeInput(AccessibilityNodeInfo input, JSONObject s, int index) {
        String text = s.optString("text");
        String old = input.getText() == null || input.isShowingHintText() ? "" : input.getText().toString();
        String value = s.optBoolean("clear", true) ? text : old + text;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) { fail("输入框不让写"); return; }
        verify(input, value, s, index, 0);
    }

    /** Apps like WeChat hide their views from accessibility: put the text on the clipboard, long-press the field, tap 粘贴. */
    private void pasteAt(JSONObject s, int index) {
        String text = s.optString("text");
        android.content.ClipboardManager cm = (android.content.ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE);
        try { cm.setPrimaryClip(android.content.ClipData.newPlainText("rabbit", text)); }
        catch (RuntimeException e) { fail("放不进剪贴板：" + e.getMessage()); return; }
        float x = px(s, "x"), y = py(s, "y");
        gesture(x, y, x, y, 800, () -> later(() -> findPaste(index, System.currentTimeMillis() + 2500), 400));
    }

    private void findPaste(int index, long deadline) {
        AccessibilityNodeInfo node = findText("粘贴", false);
        if (node == null) node = findText("Paste", false);
        if (node != null) {
            Rect r = new Rect(); node.getBoundsInScreen(r);
            gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60, () -> ok(index, "读不到输入框，已用剪贴板粘贴（没法读回核对，看一眼图）", 600));
            return;
        }
        if (System.currentTimeMillis() < deadline) { later(() -> findPaste(index, deadline), 250); return; }
        fail("字已放进剪贴板、也长按了，但没找到「粘贴」，看图点它");
    }

    /** Web pages update the field a moment later, so read back a few times before calling it a mismatch. */
    private void verify(AccessibilityNodeInfo input, String value, JSONObject s, int index, int tries) {
        input.refresh();
        String now = input.getText() == null ? "" : input.getText().toString();
        boolean verified = input.isPassword() || now.equals(value);
        if (!verified && tries < 5) { later(() -> verify(input, value, s, index, tries + 1), 250); return; }
        if (!verified) { fail("写进去后读回来不一致：「" + clip(now, 30) + "」"); return; }
        if (s.optBoolean("enter")) {
            final AccessibilityNodeInfo field = input;
            later(() -> {
                if (field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) ok(index, "已核对并回车", 700);
                else fail("字写好了，但回车没按下去（可能要点发送按钮）");
            }, 200);
            return;
        }
        ok(index, input.isPassword() ? "密码框不读回" : "已核对", 300);
    }

    private void collectEditable(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 40 || out.size() > 20) return;
        if (node.isEditable() && node.isVisibleToUser() && node.isEnabled()) out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) collectEditable(node.getChild(i), out, depth + 1);
    }

    /** Exact label match first, then contains. fullyVisible asks for the whole node to be on screen. */
    private AccessibilityNodeInfo findText(String text, boolean fullyVisible) {
        String wanted = text.toLowerCase(Locale.ROOT).trim();
        AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[2];
        for (AccessibilityNodeInfo root : roots()) searchText(root, wanted, fullyVisible, best, 0);
        return best[0] != null ? best[0] : best[1];
    }

    private void searchText(AccessibilityNodeInfo node, String wanted, boolean fully, AccessibilityNodeInfo[] best, int depth) {
        if (node == null || depth > 40 || best[0] != null) return;
        if (node.isVisibleToUser()) {
            String label = label(node).toLowerCase(Locale.ROOT);
            if (!label.isEmpty() && label.contains(wanted)) {
                Rect r = new Rect(); node.getBoundsInScreen(r);
                boolean inside = !fully || (r.top >= screen.top && r.bottom <= screen.bottom && r.left >= screen.left && r.right <= screen.right);
                if (inside && r.width() > 0 && r.height() > 0) {
                    if (label.equals(wanted)) best[0] = node; else if (best[1] == null) best[1] = node;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) searchText(node.getChild(i), wanted, fully, best, depth + 1);
    }

    private String signature() {
        StringBuilder sb = new StringBuilder();
        for (AccessibilityNodeInfo root : roots()) sign(root, sb, 0);
        return sb.toString();
    }
    private void sign(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 40 || sb.length() > 4000) return;
        if (node.isVisibleToUser()) {
            String l = label(node);
            if (!l.isEmpty()) { Rect r = new Rect(); node.getBoundsInScreen(r); sb.append(l).append('@').append(r.top).append(';'); }
        }
        for (int i = 0; i < node.getChildCount(); i++) sign(node.getChild(i), sb, depth + 1);
    }

    private static String label(AccessibilityNodeInfo node) {
        if (node.isPassword()) return "";
        CharSequence t = node.getText();
        if (t != null && t.toString().trim().length() > 0) return t.toString().trim();
        CharSequence d = node.getContentDescription();
        return d == null ? "" : d.toString().trim();
    }

    /** The app in front plus dialogs and system panels above it; never our own floating rabbit. */
    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        String own = service.getPackageName();
        try {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            int activeLayer = Integer.MIN_VALUE;
            for (AccessibilityWindowInfo w : windows) if (w.isActive() && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) activeLayer = w.getLayer();
            for (AccessibilityWindowInfo w : windows) {
                int type = w.getType();
                Rect b = new Rect(); w.getBoundsInScreen(b);
                boolean app = type == AccessibilityWindowInfo.TYPE_APPLICATION && (w.isActive() || w.getLayer() > activeLayer);
                boolean system = type == AccessibilityWindowInfo.TYPE_SYSTEM && b.height() > screen.height() * 0.15f;
                if (!app && !system) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null || own.contentEquals(String.valueOf(root.getPackageName()))) continue;
                out.add(root);
            }
        } catch (Exception ignored) { }
        if (out.isEmpty()) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null) out.add(root);
        }
        return out;
    }

    private void read() {
        JSONObject ui = new JSONObject();
        JSONArray elements = new JSONArray();
        String pkg = "";
        try {
            List<AccessibilityNodeInfo> roots = roots();
            for (AccessibilityNodeInfo root : roots) {
                if (pkg.isEmpty() && root.getPackageName() != null) pkg = root.getPackageName().toString();
                walk(root, false, elements, 0);
            }
            ui.put("width", screen.width());
            ui.put("height", screen.height());
            ui.put("pkg", pkg);
            ui.put("app", appName(pkg));
            if (service instanceof WindowHint && !roots.isEmpty()) {
                String window = ((WindowHint) service).windowFor(pkg, roots.get(0).getWindowId());
                if (!window.isEmpty()) ui.put("window_class", window);
            }
            if (roots.isEmpty()) ui.put("note", "读不到界面结构");
            else if (elements.length() >= MAX_ELEMENTS) ui.put("note", "元素太多，只列了前 " + MAX_ELEMENTS + " 个");
            ui.put("elements", elements);
        } catch (Exception ignored) { }
        if (!image) { done.finish(results, ui, null); return; }
        shoot(ui);
    }

    private String appName(String pkg) {
        if (pkg.isEmpty()) return "";
        try {
            PackageManager pm = service.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception error) { return pkg; }
    }

    private void walk(AccessibilityNodeInfo node, boolean insideTappable, JSONArray out, int depth) {
        if (node == null || depth > 45 || out.length() >= MAX_ELEMENTS || !node.isVisibleToUser()) return;
        String own = label(node);
        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
        boolean tappable = node.isClickable() || node.isLongClickable() || node.isCheckable();
        if (node.isEditable()) {
            String hint = node.getHintText() == null ? "" : node.getHintText().toString();
            String value = node.isShowingHintText() ? "" : (node.getText() == null ? "" : node.getText().toString());
            if (node.isPassword()) value = value.isEmpty() ? "" : "••••";
            String shown = value.isEmpty() ? (hint.isEmpty() ? "" : "提示：" + hint) : value;
            emit(out, node, "input", shown);
            return;
        }
        if (tappable && !insideTappable) {
            String text = own.isEmpty() ? merged(node) : own;
            String role = node.isCheckable() ? (cls.contains("Switch") || cls.contains("Toggle") ? "switch" : "check")
                    : cls.contains("Tab") ? "tab" : (text.isEmpty() && cls.contains("Image")) ? "image" : "button";
            emit(out, node, role, text);
        } else if (!own.isEmpty() && !insideTappable) {
            emit(out, node, cls.contains("Image") ? "image" : "text", own);
        } else if (node.isScrollable() && !insideTappable) {
            emit(out, node, "item", "可滚动区域");
        }
        boolean inside = insideTappable || tappable;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            // A nested button or field inside a tappable row still gets its own number.
            if (inside && !(child.isClickable() || child.isEditable() || child.getChildCount() > 0)) continue;
            walk(child, inside && !(child.isClickable() || child.isEditable()), out, depth + 1);
        }
    }

    private String merged(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        mergeInto(node, sb, 0);
        return clip(sb.toString().trim(), 60);
    }
    private void mergeInto(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 8 || sb.length() > 60) return;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null || !child.isVisibleToUser()) continue;
            String l = label(child);
            if (!l.isEmpty()) sb.append(l).append(' ');
            else mergeInto(child, sb, depth + 1);
        }
    }

    private void emit(JSONArray out, AccessibilityNodeInfo node, String role, String text) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (!r.intersect(screen) || r.width() < 2 || r.height() < 2) return;
        StringBuilder f = new StringBuilder();
        if (node.isChecked()) f.append('c');
        if (node.isSelected()) f.append('s');
        if (node.isFocused()) f.append('f');
        if (!node.isEnabled()) f.append('d');
        if (node.isClickable()) f.append('k');
        if (node.isLongClickable()) f.append('l');
        if (node.isScrollable()) f.append('r');
        try {
            JSONObject e = new JSONObject();
            e.put("r", role);
            String id = node.getViewIdResourceName();
            if (id != null && id.length() <= 160) e.put("view_id", id);
            e.put("t", clip(text.replace('\n', ' '), 80));
            e.put("f", f.toString());
            e.put("b", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom));
            out.put(e);
        } catch (Exception ignored) { }
    }

    private static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "…"; }

    private void shoot(JSONObject ui) {
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, service.getMainExecutor(), new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    HardwareBuffer buffer = result.getHardwareBuffer();
                    String jpeg = null;
                    Bitmap hardware = null, copy = null, scaled = null;
                    try {
                        hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (hardware != null) {
                            copy = hardware.copy(Bitmap.Config.ARGB_8888, false);
                            float ratio = Math.min(1f, 1000f / Math.max(copy.getWidth(), copy.getHeight()));
                            scaled = Bitmap.createScaledBitmap(copy, Math.max(1, Math.round(copy.getWidth() * ratio)), Math.max(1, Math.round(copy.getHeight() * ratio)), true);
                            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                            scaled.compress(Bitmap.CompressFormat.JPEG, 70, bytes);
                            jpeg = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (scaled != null && scaled != copy) scaled.recycle();
                        if (copy != null) copy.recycle();
                        if (hardware != null) hardware.recycle();
                        buffer.close();
                    }
                    done.finish(results, ui, jpeg);
                }
                @Override public void onFailure(int code) { done.finish(results, ui, null); }
            });
        } catch (Exception error) { done.finish(results, ui, null); }
    }
}
