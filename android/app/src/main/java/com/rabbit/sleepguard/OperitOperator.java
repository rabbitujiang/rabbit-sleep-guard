package com.rabbit.sleepguard;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Executes Poki-style look/do batches through Operit's standalone accessibility provider,
 * supporting gestures, UI tree inspection, view_id safety checks, and direct Chinese text input.
 */
final class OperitOperator {
    static final class Outcome {
        final JSONArray results;
        final JSONObject ui;
        Outcome(JSONArray results, JSONObject ui) {
            this.results = results;
            this.ui = ui;
        }
    }

    private static final class StepNote {
        final boolean ok;
        final String note;
        StepNote(boolean ok, String note) { this.ok = ok; this.note = note; }
        static StepNote pass(String note) { return new StepNote(true, note); }
        static StepNote fail(String note) { return new StepNote(false, note); }
    }

    private static final int MAX_ELEMENTS = 300;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> IME_ENTER_LABELS = new HashSet<>(Arrays.asList(
            "发送", "搜索", "前往", "完成", "确定", "回车", "提交", "下一步",
            "send", "search", "go", "done", "enter", "next"
    ));

    private final Context context;
    private final OperitLink.Session session;
    private final BooleanSupplier allowed;
    private final Rect screen;
    private final JSONArray results = new JSONArray();

    OperitOperator(Context context, OperitLink.Session session, BooleanSupplier allowed) {
        this.context = context;
        this.session = session;
        this.allowed = allowed;
        this.screen = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE))
                .getMaximumWindowMetrics().getBounds();
    }

    Outcome execute(JSONArray steps) {
        JSONArray list = steps == null ? new JSONArray() : steps;
        for (int i = 0; i < list.length(); i++) {
            if (!stillAllowed()) return new Outcome(results, null);
            JSONObject s = list.optJSONObject(i);
            StepNote outcome;
            if (s == null) {
                outcome = StepNote.fail("步骤为空");
            } else {
                try {
                    outcome = perform(s);
                } catch (Exception error) {
                    outcome = StepNote.fail("出错：" + error.getClass().getSimpleName());
                }
            }
            putResult(outcome.ok, outcome.note);
            if (!outcome.ok) {
                sleep(350);
                break;
            }
        }
        if (!stillAllowed()) return new Outcome(results, null);
        if (list.length() > 0) sleep(150);
        JSONObject ui = stillAllowed() ? readUi() : null;
        return new Outcome(results, ui);
    }

    private boolean stillAllowed() {
        return !Thread.currentThread().isInterrupted() && allowed.getAsBoolean();
    }

    private int px(JSONObject s, String key) {
        return clamp((int) Math.round(s.optDouble(key) * screen.width()), screen.width());
    }

    private int py(JSONObject s, String key) {
        return clamp((int) Math.round(s.optDouble(key) * screen.height()), screen.height());
    }

    private static int clamp(int v, int max) {
        return Math.max(1, Math.min(Math.max(1, max - 2), v));
    }

    private StepNote perform(JSONObject s) throws RemoteException {
        String type = s.optString("type");
        String viewId = s.optString("view_id");
        if (!viewId.isEmpty()) {
            if (!s.has("x") || !s.has("y")) return StepNote.fail("控件已变化，请重新读屏后再操作");
            OperitXml.Node root = readTree();
            OperitXml.Node target = OperitXml.resolveRef(root, viewId, px(s, "x"), py(s, "y"));
            if (target == null) return StepNote.fail("控件已变化，请重新读屏后再操作");
        }

        switch (type) {
            case "tap": {
                if (!session.performClick(px(s, "x"), py(s, "y"))) return StepNote.fail("手势没发出去");
                sleep(450);
                return StepNote.pass(null);
            }
            case "long_press": {
                if (!session.performLongPress(px(s, "x"), py(s, "y"))) return StepNote.fail("长按没发出去");
                sleep(950);
                return StepNote.pass(null);
            }
            case "swipe": {
                long dur = Math.max(80L, Math.min(3000L, s.optLong("duration_ms", 300L)));
                if (!session.performSwipe(px(s, "x"), py(s, "y"), px(s, "to_x"), py(s, "to_y"), dur)) {
                    return StepNote.fail("滑动手势没发出去");
                }
                sleep(dur + 400L);
                return StepNote.pass(null);
            }
            case "wait": {
                sleep(Math.max(0L, Math.min(5000L, s.optLong("ms"))));
                return StepNote.pass(null);
            }
            case "key":
                return performKey(s.optString("key"));
            case "launch":
                return performLaunch(s.optString("app"));
            case "tap_text":
                return performTapText(s.optString("text"));
            case "scroll_to":
                return performScrollTo(s);
            case "type":
                return performType(s);
            default:
                return StepNote.fail("不认识的动作");
        }
    }

    private StepNote performKey(String key) throws RemoteException {
        int action;
        switch (key) {
            case "back": action = AccessibilityService.GLOBAL_ACTION_BACK; break;
            case "home": action = AccessibilityService.GLOBAL_ACTION_HOME; break;
            case "recents": action = AccessibilityService.GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS; break;
            case "enter": return performEnter(false);
            default: return StepNote.fail("不认识的按键");
        }
        if (!session.performGlobalAction(action)) return StepNote.fail("系统没接受这个按键");
        sleep(650);
        return StepNote.pass(null);
    }

    private StepNote performEnter(boolean afterTyping) throws RemoteException {
        if (ShizukuShell.ready()) {
            String out = runShizuku("input keyevent 66");
            if (out != null && out.startsWith("0\n")) {
                sleep(600);
                return StepNote.pass(afterTyping ? "已输入并回车" : null);
            }
        }
        OperitXml.Node root = readTree();
        OperitXml.Node actionKey = findKeyboardActionButton(root);
        if (actionKey != null) {
            int cx = clamp(actionKey.centerX(), screen.width());
            int cy = clamp(actionKey.centerY(), screen.height());
            if (session.performClick(cx, cy)) {
                sleep(600);
                return StepNote.pass(afterTyping ? "已输入并点击「" + actionKey.label() + "」" : null);
            }
        }
        return StepNote.fail(afterTyping
                ? "字写好了，但回车没按下去（可能要点发送按钮）"
                : "没有找到可触发的回车/发送键");
    }

    private OperitXml.Node findKeyboardActionButton(OperitXml.Node root) {
        if (root == null) return null;
        int minY = (int) (screen.height() * 0.52f);
        OperitXml.Node[] found = new OperitXml.Node[1];
        walkForImeAction(root, minY, found, 0);
        return found[0];
    }

    private void walkForImeAction(OperitXml.Node node, int minY, OperitXml.Node[] found, int depth) {
        if (node == null || depth > 45 || found[0] != null) return;
        if (node.hasBounds && node.centerY() >= minY) {
            String label = node.label().toLowerCase(Locale.ROOT);
            if (!label.isEmpty() && IME_ENTER_LABELS.contains(label)) {
                found[0] = node;
                return;
            }
        }
        for (OperitXml.Node child : node.children) walkForImeAction(child, minY, found, depth + 1);
    }

    private StepNote performLaunch(String app) {
        PackageManager pm = context.getPackageManager();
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
        if (intent == null) return StepNote.fail("手机上没找到叫「" + app + "」的应用");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            context.startActivity(intent);
            sleep(1400);
            return StepNote.pass("已打开 " + name);
        } catch (Exception blocked) {
            ComponentName comp = intent.getComponent();
            if (comp != null && ShizukuShell.ready()) {
                String out = runShizuku("am start -n " + ShizukuShell.quote(comp.flattenToShortString()));
                if (out != null && out.startsWith("0\n")) {
                    sleep(1400);
                    return StepNote.pass("已打开 " + name);
                }
            }
            return StepNote.fail("系统不让打开 " + name);
        }
    }

    private StepNote performTapText(String wanted) throws RemoteException {
        long deadline = System.currentTimeMillis() + 4000L;
        while (stillAllowed()) {
            OperitXml.Node root = readTree();
            OperitXml.Node hit = OperitXml.findText(root, wanted, false, screen.width(), screen.height());
            if (hit != null) {
                int cx = clamp((Math.max(0, hit.left) + Math.min(screen.width(), hit.right)) / 2, screen.width());
                int cy = clamp((Math.max(0, hit.top) + Math.min(screen.height(), hit.bottom)) / 2, screen.height());
                if (!session.performClick(cx, cy)) return StepNote.fail("手势没发出去");
                sleep(500);
                return StepNote.pass(null);
            }
            if (System.currentTimeMillis() >= deadline) break;
            sleep(450);
        }
        return StepNote.fail("屏幕上没找到「" + wanted + "」");
    }

    private StepNote performScrollTo(JSONObject s) throws RemoteException {
        String text = s.optString("text");
        int max = s.optInt("max", 6);
        String dir = s.optString("direction", "down");
        String lastSig = null;
        for (int swipes = 0; stillAllowed(); swipes++) {
            OperitXml.Node root = readTree();
            if (OperitXml.findText(root, text, true, screen.width(), screen.height()) != null) {
                sleep(250);
                return StepNote.pass(swipes == 0 ? "本来就在屏幕上" : "翻了 " + swipes + " 下找到了");
            }
            String sig = OperitXml.signature(root);
            if (lastSig != null && !sig.isEmpty() && sig.equals(lastSig)) {
                return StepNote.fail("翻到头了也没找到「" + text + "」");
            }
            if (swipes >= max) {
                return StepNote.fail("翻了 " + swipes + " 下还没找到「" + text + "」");
            }
            lastSig = sig;
            int cx = screen.width() / 2, cy = screen.height() / 2;
            int dx = Math.round(screen.width() * 0.3f), dy = Math.round(screen.height() * 0.3f);
            int x1 = cx, y1 = cy, x2 = cx, y2 = cy;
            if ("down".equals(dir)) { y1 = cy + dy; y2 = cy - dy; }
            else if ("up".equals(dir)) { y1 = cy - dy; y2 = cy + dy; }
            else if ("right".equals(dir)) { x1 = cx + dx; x2 = cx - dx; }
            else { x1 = cx - dx; x2 = cx + dx; }
            if (!session.performSwipe(clamp(x1, screen.width()), clamp(y1, screen.height()),
                    clamp(x2, screen.width()), clamp(y2, screen.height()), 300L)) {
                return StepNote.fail("滑动手势没发出去");
            }
            sleep(750);
        }
        return StepNote.fail("操作已中止");
    }

    private StepNote performType(JSONObject s) throws RemoteException {
        boolean pointed = s.has("x") && s.has("y");
        Integer targetX = pointed ? px(s, "x") : null;
        Integer targetY = pointed ? py(s, "y") : null;
        String rememberedViewId = s.optString("view_id");
        String oldTextBeforeClick = "";

        if (pointed) {
            OperitXml.Node preRoot = readTree();
            OperitXml.Node preInput = OperitXml.deepestInputAt(preRoot, targetX, targetY);
            if (preInput != null) {
                if (rememberedViewId.isEmpty() && !preInput.viewId.isEmpty()) {
                    rememberedViewId = preInput.viewId;
                }
                oldTextBeforeClick = preInput.text;
            }
            if (!session.performClick(targetX, targetY)) return StepNote.fail("点击输入框失败");
            sleep(480);
        }

        String text = s.optString("text");
        boolean clear = s.optBoolean("clear", true);
        OperitXml.Node root = readTree();
        String focusedBounds = session.findFocusedNodeId();

        List<String> candidates = OperitXml.inputCandidates(
                root, focusedBounds, rememberedViewId, targetX, targetY, screen.width(), screen.height());

        for (String boundsId : candidates) {
            String value = text;
            if (!clear) {
                OperitXml.Node node = OperitXml.findByRawBounds(root, boundsId, 0);
                String existing = node != null ? node.text : oldTextBeforeClick;
                value = (existing == null ? "" : existing) + text;
            }
            if (session.setTextOnNode(boundsId, value)) {
                sleep(300);
                if (s.optBoolean("enter")) return performEnter(true);
                return StepNote.pass("已输入");
            }
        }

        // Fallback for custom views (e.g. hybrid/WebView inputs): clipboard + long press + 粘贴
        int[] pastePoint = resolvePasteTarget(focusedBounds, targetX, targetY);
        if (pastePoint != null) {
            String fallbackValue = clear ? text : oldTextBeforeClick + text;
            StepNote pasted = pasteViaClipboard(fallbackValue, pastePoint[0], pastePoint[1]);
            if (pasted.ok) {
                if (s.optBoolean("enter")) return performEnter(true);
                return pasted;
            }
        }

        if (text.matches("[\\x20-\\x7E]*") && ShizukuShell.ready()) {
            String out = runShizuku("input text " + ShizukuShell.quote(text.replace(" ", "%s")));
            if (out != null && out.startsWith("0\n")) {
                sleep(300);
                if (s.optBoolean("enter")) return performEnter(true);
                return StepNote.pass("已通过 Shizuku 输入");
            }
        }

        return StepNote.fail("没找到可写入的输入框，请重新读屏并指定输入框");
    }

    private int[] resolvePasteTarget(String focusedBounds, Integer targetX, Integer targetY) {
        int[] b = OperitXml.parseBounds(focusedBounds);
        if (b != null && b[2] > b[0] && b[3] > b[1]) {
            return new int[]{
                    clamp((b[0] + b[2]) / 2, screen.width()),
                    clamp((b[1] + b[3]) / 2, screen.height())
            };
        }
        if (targetX != null && targetY != null) return new int[]{targetX, targetY};
        return null;
    }

    private StepNote pasteViaClipboard(String text, int x, int y) throws RemoteException {
        boolean[] copied = {false};
        String[] err = {null};
        CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("rabbit", text));
                    copied[0] = true;
                }
            } catch (RuntimeException e) {
                err[0] = e.getMessage();
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        if (!copied[0]) return StepNote.fail("放不进剪贴板" + (err[0] != null ? "：" + err[0] : ""));
        if (!session.performLongPress(x, y)) return StepNote.fail("长按输入框失败");
        sleep(950);
        long deadline = System.currentTimeMillis() + 2200L;
        while (stillAllowed() && System.currentTimeMillis() < deadline) {
            OperitXml.Node root = readTree();
            OperitXml.Node paste = OperitXml.findText(root, "粘贴", false, screen.width(), screen.height());
            if (paste == null) paste = OperitXml.findText(root, "Paste", false, screen.width(), screen.height());
            if (paste != null) {
                int px = clamp(paste.centerX(), screen.width());
                int py = clamp(paste.centerY(), screen.height());
                if (session.performClick(px, py)) {
                    sleep(550);
                    return StepNote.pass("已用剪贴板粘贴");
                }
            }
            sleep(250);
        }
        return StepNote.fail("字已放进剪贴板但未找到「粘贴」按钮");
    }

    private OperitXml.Node readTree() throws RemoteException {
        return OperitXml.parse(session.getUiHierarchy());
    }

    private JSONObject readUi() {
        JSONObject ui = new JSONObject();
        JSONArray elements = new JSONArray();
        try {
            ui.put("width", screen.width());
            ui.put("height", screen.height());
            OperitXml.Node root = readTree();
            String pkg = root != null ? root.pkg : "";
            ui.put("pkg", pkg);
            ui.put("app", appName(pkg));
            String windowClass = session.getCurrentActivityName();
            if (windowClass != null && !windowClass.isEmpty()) {
                ui.put("window_class", windowClass);
            }
            if (root == null) {
                ui.put("note", "读不到界面结构");
            } else {
                walk(root, false, elements, 0);
                if (elements.length() >= MAX_ELEMENTS) {
                    ui.put("note", "元素太多，只列了前 " + MAX_ELEMENTS + " 个");
                }
            }
            ui.put("elements", elements);
        } catch (Exception error) {
            try {
                ui.put("width", screen.width()).put("height", screen.height())
                        .put("elements", elements).put("note", "读屏异常");
            } catch (Exception ignored) { }
        }
        return ui;
    }

    private void walk(OperitXml.Node node, boolean insideTappable, JSONArray out, int depth) {
        if (node == null || depth > 45 || out.length() >= MAX_ELEMENTS) return;
        String own = node.label();
        String cls = node.cls;
        boolean tappable = node.clickable || node.isCheckable();
        if (node.isInput()) {
            emit(out, node, "input", own);
            return;
        }
        if (tappable && !insideTappable) {
            String shown = own.isEmpty() ? OperitXml.mergedLabel(node) : own;
            String role = (cls.contains("Switch") || cls.contains("Toggle")) ? "switch"
                    : node.isCheckable() ? "check"
                    : cls.contains("Tab") ? "tab"
                    : (shown.isEmpty() && cls.contains("Image")) ? "image" : "button";
            emit(out, node, role, shown);
        } else if (!own.isEmpty() && !insideTappable) {
            emit(out, node, cls.contains("Image") ? "image" : "text", own);
        } else if (node.isScrollable() && !insideTappable) {
            emit(out, node, "item", "可滚动区域");
        }
        boolean inside = insideTappable || tappable;
        for (OperitXml.Node child : node.children) {
            if (inside && !(child.clickable || child.isInput() || !child.children.isEmpty())) continue;
            walk(child, inside && !(child.clickable || child.isInput()), out, depth + 1);
        }
    }

    private void emit(JSONArray out, OperitXml.Node node, String role, String text) {
        if (!node.hasBounds) return;
        Rect r = new Rect(node.left, node.top, node.right, node.bottom);
        if (!r.intersect(screen) || r.width() < 2 || r.height() < 2) return;
        StringBuilder f = new StringBuilder();
        if (node.focused) f.append('f');
        if (node.clickable) f.append('k');
        if (node.isScrollable()) f.append('r');
        try {
            JSONObject e = new JSONObject();
            e.put("r", role);
            if (!node.viewId.isEmpty() && node.viewId.length() <= 160) e.put("view_id", node.viewId);
            String clean = text == null ? "" : text.replace('\n', ' ').trim();
            e.put("t", clean.length() <= 80 ? clean : clean.substring(0, 80) + "…");
            e.put("f", f.toString());
            e.put("b", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom));
            out.put(e);
        } catch (Exception ignored) { }
    }

    private String appName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            PackageManager pm = context.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception error) {
            return pkg;
        }
    }

    private void putResult(boolean ok, String note) {
        try {
            JSONObject r = new JSONObject().put("ok", ok);
            if (note != null) r.put("note", note);
            results.put(r);
        } catch (Exception ignored) { }
    }

    private static String runShizuku(String command) {
        String[] box = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        ShizukuShell.run(command, (ok, output) -> { box[0] = output; latch.countDown(); });
        try { latch.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return box[0];
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
