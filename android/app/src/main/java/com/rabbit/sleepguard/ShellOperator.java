package com.rabbit.sleepguard;

import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Operit-style fallback when no accessibility is available: the same steps, done through the
 * Shizuku shell (input tap/swipe/keyevent/text, uiautomator dump).
 */
final class ShellOperator {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Pattern NODE = Pattern.compile("<node ([^>]*?)/?>");
    private static final Pattern BOUNDS = Pattern.compile("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]");
    private final Rect screen;
    private final BooleanSupplier allowed;
    private final JSONArray results = new JSONArray();

    ShellOperator(Context context, BooleanSupplier allowed) {
        screen = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getMaximumWindowMetrics().getBounds();
        this.allowed = allowed;
    }

    static boolean ready() { return ShizukuShell.ready(); }

    void run(JSONArray steps, HandsLink.Done done) {
        new Thread(() -> {
            JSONArray list = steps == null ? new JSONArray() : steps;
            for (int i = 0; i < list.length(); i++) {
                if (!allowed.getAsBoolean()) { MAIN.post(() -> done.finish(results, null, null)); return; }
                JSONObject s = list.optJSONObject(i);
                String note;
                try { note = s == null ? "步骤为空" : perform(s); }
                catch (Exception error) { note = "出错：" + error.getClass().getSimpleName(); }
                put(note == null, note);
                if (note != null) break;
                sleep(i == list.length() - 1 ? 500 : 350);
            }
            JSONObject ui = allowed.getAsBoolean() ? read() : null;
            MAIN.post(() -> done.finish(results, ui, null));
        }, "rabbit-shell-operator").start();
    }

    private int px(JSONObject s, String k) { return clamp((int) (s.optDouble(k) * screen.width()), screen.width()); }
    private int py(JSONObject s, String k) { return clamp((int) (s.optDouble(k) * screen.height()), screen.height()); }
    private static int clamp(int v, int max) { return Math.max(1, Math.min(max - 2, v)); }

    /** Returns null on success, otherwise a failure note. */
    private String perform(JSONObject s) {
        if (s.has("view_id")) return "帮手连接已变化，请重新读屏后再操作";
        switch (s.optString("type")) {
            case "tap": return ok(sh("input tap " + px(s, "x") + " " + py(s, "y")));
            case "long_press": return ok(sh("input swipe " + px(s, "x") + " " + py(s, "y") + " " + px(s, "x") + " " + py(s, "y") + " 800"));
            case "swipe": return ok(sh("input swipe " + px(s, "x") + " " + py(s, "y") + " " + px(s, "to_x") + " " + py(s, "to_y") + " "
                    + Math.max(80, Math.min(3000, s.optLong("duration_ms", 300)))));
            case "wait": sleep(Math.max(0, Math.min(5000, s.optLong("ms")))); return null;
            case "key": return key(s.optString("key"));
            case "tap_text": return tapText(s.optString("text"));
            case "type": {
                if (s.has("x") && s.has("y")) { String n = ok(sh("input tap " + px(s, "x") + " " + py(s, "y"))); if (n != null) return n; sleep(450); }
                String text = s.optString("text");
                if (!text.matches("[\\x20-\\x7E]*")) return "Shizuku模式只能输英文、数字和符号";
                return ok(sh("input text " + ShizukuShell.quote(text.replace(" ", "%s"))));
            }
            case "launch": return "Shizuku模式还不会按名字打开应用，先点桌面图标";
            default: return "Shizuku模式不支持这个动作";
        }
    }

    private String key(String key) {
        switch (key) {
            case "back": return ok(sh("input keyevent 4"));
            case "home": return ok(sh("input keyevent 3"));
            case "recents": return ok(sh("input keyevent 187"));
            case "enter": return ok(sh("input keyevent 66"));
            case "notifications": return ok(sh("cmd statusbar expand-notifications"));
            default: return "不认识的按键";
        }
    }

    private String tapText(String wanted) {
        long until = System.currentTimeMillis() + 4000;
        do {
            String xml = dump();
            Matcher m = NODE.matcher(xml == null ? "" : xml);
            while (m.find()) {
                String a = m.group(1);
                if (!attr(a, "text").contains(wanted) && !attr(a, "content-desc").contains(wanted)) continue;
                Matcher b = BOUNDS.matcher(attr(a, "bounds"));
                if (!b.find()) continue;
                int x = (Integer.parseInt(b.group(1)) + Integer.parseInt(b.group(3))) / 2;
                int y = (Integer.parseInt(b.group(2)) + Integer.parseInt(b.group(4))) / 2;
                return ok(sh("input tap " + x + " " + y));
            }
            sleep(500);
        } while (System.currentTimeMillis() < until);
        return "屏幕上没找到「" + wanted + "」";
    }

    private JSONObject read() {
        JSONObject ui = new JSONObject();
        JSONArray elements = new JSONArray();
        try {
            ui.put("width", screen.width()).put("height", screen.height()).put("via", "shizuku");
            String xml = dump();
            if (xml == null) { ui.put("note", "读不到界面结构").put("elements", elements); return ui; }
            Matcher m = NODE.matcher(xml);
            String pkg = null;
            while (m.find() && elements.length() < 300) {
                String a = m.group(1);
                if (pkg == null) pkg = attr(a, "package");
                String text = attr(a, "text");
                if (text.isEmpty()) text = attr(a, "content-desc");
                boolean click = "true".equals(attr(a, "clickable")), edit = attr(a, "class").contains("EditText");
                if (text.isEmpty() && !click && !edit) continue;
                Matcher b = BOUNDS.matcher(attr(a, "bounds"));
                if (!b.find()) continue;
                String cls = attr(a, "class");
                JSONObject e = new JSONObject();
                e.put("r", edit ? "input" : cls.substring(cls.lastIndexOf('.') + 1));
                e.put("t", text.length() <= 80 ? text.replace('\n', ' ') : text.substring(0, 80) + "…");
                e.put("f", (click ? "c" : "") + (edit ? "e" : "") + ("true".equals(attr(a, "scrollable")) ? "s" : ""));
                e.put("b", new JSONArray().put(Integer.parseInt(b.group(1))).put(Integer.parseInt(b.group(2)))
                        .put(Integer.parseInt(b.group(3))).put(Integer.parseInt(b.group(4))));
                elements.put(e);
            }
            if (pkg != null) ui.put("pkg", pkg);
            ui.put("elements", elements);
        } catch (Exception ignored) { }
        return ui;
    }

    private static String dump() {
        String out = sh("uiautomator dump /data/local/tmp/rabbit_ui.xml >/dev/null && cat /data/local/tmp/rabbit_ui.xml");
        if (out == null || !out.startsWith("0\n")) return null;
        return out.substring(2);
    }

    private static String attr(String attrs, String name) {
        Matcher m = Pattern.compile("(?:^|\\s)" + Pattern.quote(name) + "=\"([^\"]*)\"").matcher(attrs);
        return m.find() ? m.group(1).replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">") : "";
    }

    private static String ok(String out) {
        return out != null && out.startsWith("0\n") ? null : "Shizuku 执行失败";
    }

    private void put(boolean ok, String note) {
        try { JSONObject r = new JSONObject().put("ok", ok); if (note != null) r.put("note", note); results.put(r); }
        catch (Exception ignored) { }
    }

    /** Blocking wrapper around the async Shizuku shell. */
    private static String sh(String command) {
        String[] box = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        ShizukuShell.run(command, (ok, output) -> { box[0] = output; latch.countDown(); });
        try { latch.await(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return box[0];
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
}
