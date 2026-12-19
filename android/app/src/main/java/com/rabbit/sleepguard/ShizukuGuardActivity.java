package com.rabbit.sleepguard;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Full-screen guard page for the Shizuku path; a normal activity, no overlay permission. */
public final class ShizukuGuardActivity extends Activity {
    private GuardPreferences preferences;
    private GuardApiClient api;
    private final Handler main = new Handler(Looper.getMainLooper());

    static Intent intent(Context context, int attempts, boolean revoked) {
        return new Intent(context, ShizukuGuardActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("attempts", attempts)
                .putExtra("revoked", revoked);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = new GuardPreferences(this);
        api = new GuardApiClient(preferences);
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        OrbController.guardVisible(true, true);
    }

    @Override protected void onStop() {
        OrbController.guardVisible(true, false);
        super.onStop();
    }

    private void render() {
        Intent intent = getIntent();
        int attempts = Math.max(1, intent.getIntExtra("attempts", preferences.attempts()));
        boolean revoked = intent.getBooleanExtra("revoked", preferences.unlocksRevoked());
        String stage = GuardSession.stageFor(attempts);
        String appName = preferences.guardedAppName();

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(30), dp(48), dp(30), dp(42));
        card.setBackgroundColor(Color.rgb(14, 19, 32));

        card.addView(text("被比比抓到了", 28f, Color.WHITE, true, 0));
        card.addView(text(GuardSession.stageLabel(stage), 14f,
                stage.equals("refused_sleep") ? Color.rgb(255, 157, 166) : Color.rgb(171, 154, 244), true, 16));
        card.addView(text(GuardSession.messageFor(appName, attempts, stage, revoked), 18f,
                Color.rgb(202, 210, 235), false, 18));

        Button sleep = button("回去睡觉", Color.rgb(125, 79, 232), Color.WHITE);
        sleep.setOnClickListener(view -> goBackToSleep());
        LinearLayout.LayoutParams primary = matchWrap();
        primary.topMargin = dp(26);
        card.addView(sleep, primary);

        if (!revoked) {
            Button unlock = button("申请临时解锁", Color.TRANSPARENT, Color.rgb(211, 203, 241));
            unlock.setOnClickListener(view -> requestUnlock(appName, unlock));
            LinearLayout.LayoutParams secondary = matchWrap();
            secondary.topMargin = dp(10);
            card.addView(unlock, secondary);
        }

        TextView note = text((revoked
                ? "今晚的临时解锁资格已经取消，守卫会持续到设定的结束时间。"
                : "申请记录成功后会回到桌面，不会清掉今晚的偷开次数。")
                + "\n这一次是 Shizuku 守卫拦下的 · v" + BuildConfig.VERSION_NAME, 13f, Color.rgb(139, 148, 177), false, 16);
        card.addView(note);
        setContentView(card);
    }

    private void goBackToSleep() {
        preferences.dismissGuardPage();
        goHome();
        if (preferences.lockScreen()) {
            if (ShizukuShell.ready()) {
                main.postDelayed(() -> ShizukuShell.run("input keyevent 223", null), 450L);
            } else {
                try {
                    DevicePolicyManager policy = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
                    ComponentName admin = new ComponentName(this, GuardDeviceAdminReceiver.class);
                    if (policy != null && policy.isAdminActive(admin)) policy.lockNow();
                } catch (RuntimeException ignored) {
                }
            }
        }
        finish();
    }

    private void requestUnlock(String appName, Button button) {
        button.setEnabled(false);
        button.setText("正在留下申请记录…");
        api.requestTemporaryUnlock(appName, result -> runOnUiThread(() -> {
            if (isFinishing()) return;
            if (!result.requestOk) {
                button.setEnabled(true);
                button.setText("申请暂未同步，点此重试");
                return;
            }
            preferences.dismissGuardPage();
            goHome();
            finish();
        }));
    }

    @Override public void onBackPressed() {
        goHome();
        finish();
    }

    private void goHome() {
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ignored) {
        }
    }

    private TextView text(String value, float size, int color, boolean bold, int topPadding) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setPadding(0, dp(topPadding), 0, 0);
        return view;
    }

    private Button button(String value, int background, int foreground) {
        Button button = new Button(this);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(17f);
        button.setTextColor(foreground);
        button.setMinHeight(dp(54));
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(background);
        drawable.setCornerRadius(dp(14));
        drawable.setStroke(dp(1), background == Color.TRANSPARENT ? Color.rgb(85, 91, 118) : background);
        button.setBackground(drawable);
        return button;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
