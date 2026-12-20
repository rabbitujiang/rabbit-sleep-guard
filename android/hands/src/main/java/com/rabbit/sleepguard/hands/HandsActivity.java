package com.rabbit.sleepguard.hands;

import android.app.Activity;
import android.content.Intent;
import android.database.ContentObserver;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.rabbit.sleepguard.HandsStatus;

public final class HandsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private TextView state, events;
    private boolean observing;
    private final ContentObserver changes = new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) { HandsHistory.sample(HandsActivity.this); }
    };
    private final Runnable update = new Runnable() {
        @Override public void run() {
            Boolean enabled = HandsHistory.sample(HandsActivity.this);
            boolean live = HandsAccessibilityService.instance != null;
            state.setText(HandsStatus.describe(enabled, true, live));
            state.setTextColor(live && !Boolean.FALSE.equals(enabled) ? 0xff89ebcd : 0xffffce90);
            events.setText(HandsHistory.events(HandsActivity.this));
            main.postDelayed(this, 900);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff131c2c);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(scroll);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        line("兔酱帮手 v1.2.0", 28).setTypeface(Typeface.DEFAULT_BOLD);
        state = line("", 19);
        line("在系统无障碍设置中选「兔酱帮手」，确认开启后返回这里。建议顺手点下方「查看帮手应用信息」，在电量管理里设为无限制或允许后台高耗电，并开启自启动。", 15);
        line(getString(R.string.accessibility_description), 14);
        button("去系统开启无障碍", new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        button("查看帮手应用信息", new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        line("最近记录 · 仅本机", 18).setTypeface(Typeface.DEFAULT_BOLD);
        events = line("", 13);
        events.setTextIsSelectable(true);
        line("只记录观察到的开关变化和服务回调，最新在上。进程退出期间可能缺少记录。", 13);
        try {
            getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, changes);
            observing = true;
        } catch (RuntimeException unavailable) { /* foreground sampling remains available */ }
    }

    private int dp(int n) { return Math.round(getResources().getDisplayMetrics().density * n); }
    private LinearLayout.LayoutParams row() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        return lp;
    }
    private TextView line(String label, int size) {
        TextView v = new TextView(this);
        v.setText(label);
        v.setTextSize(size);
        v.setTextColor(size >= 18 ? 0xfff6f8ff : 0xffc9d6ee);
        v.setLineSpacing(dp(4), 1);
        root.addView(v, row());
        return v;
    }
    private void button(String label, Intent intent) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> {
            try { startActivity(intent); }
            catch (RuntimeException missing) { Toast.makeText(this, "请在手机设置中搜索无障碍", Toast.LENGTH_SHORT).show(); }
        });
        root.addView(b, row());
    }
    @Override protected void onResume() { super.onResume(); update.run(); }
    @Override protected void onPause() { main.removeCallbacks(update); super.onPause(); }
    @Override protected void onDestroy() {
        if (observing) getContentResolver().unregisterContentObserver(changes);
        super.onDestroy();
    }
}
