package com.rabbit.sleepguard;

import android.Manifest;
import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class MainActivity extends Activity {
    private static final int INK = Color.rgb(244, 247, 255);
    private static final int MUTED = Color.rgb(174, 187, 220);
    private static final int SUBTLE = Color.rgb(126, 141, 179);
    private static final int ACCENT = Color.rgb(159, 142, 255);
    private static final int MINT = Color.rgb(128, 236, 213);

    private GuardPreferences preferences;
    private GuardApiClient api;
    private EditText serverUrl;
    private EditText deviceToken;
    private Switch lockScreen;
    private LinearLayout appList;
    private TextView connectionState;
    private TextView lastUpdated;
    private TextView chargingValue;
    private TextView temperatureValue;
    private TextView networkValue;
    private TextView screenValue;
    private TextView guardStatus;
    private TextView guardDetail;
    private TextView serviceDetail;
    private static final int CONSENT = 2112;
    private Button overlayPermission;
    private TextView orbDetail;
    private Button projectionButton;
    private Button storagePermissionButton;
    private Button batteryExemptButton;
    private TextView projectionDetail;
    private TextView shizukuDetail;
    private Switch shizukuSwitch;
    private TextView handsDetail;
    private final rikka.shizuku.Shizuku.OnRequestPermissionResultListener shizukuPermission =
            (requestCode, result) -> runOnUiThread(() -> {
                if (requestCode != 2104) return;
                if (result == PackageManager.PERMISSION_GRANTED) {
                    ShizukuGuardService.start(this);
                    toast("Shizuku 守卫已开启");
                } else {
                    if (shizukuSwitch != null) shizukuSwitch.setChecked(false);
                    toast("没有拿到 Shizuku 授权");
                }
            });
    private boolean guardActive;
    private final android.os.Handler healthUi = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable updateService = new Runnable() {
        @Override public void run() {
            renderService();
            renderShizuku();
            renderCompanions();
            renderHands();
            healthUi.postDelayed(this, 1500L);
        }
    };
    private BatteryMoonView batteryMoon;
    private final List<AppChoice> appChoices = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = new GuardPreferences(this);
        api = new GuardApiClient(preferences);
        CrashLog.install(this);
        CrashLog.reportPending(this, api);
        GuardNotification.createChannels(this);
        requestNotificationPermission();
        styleSystemBars();
        setContentView(buildContent());
        refreshStatus();
        try { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermission); }
        catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        try { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermission); }
        catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        FloatingRabbitService.sync(this, preferences);
        OperitLink.setUiVisible(this, true);
        ShizukuShell.connect(this);
        KeepAliveHelper.applyShizukuExemptions(this);
        ProjectionService.resume(this);
        if (guardStatus != null) refreshStatus();
        healthUi.removeCallbacks(updateService);
        updateService.run();
        UsageSync.schedule(this, true);
        if (preferences.shizukuGuard() && !ShizukuGuardService.running) {
            try { ShizukuGuardService.start(this); }
            catch (RuntimeException error) { CrashLog.caught(this, "shizukuStart", error); }
        }
    }

    @Override
    protected void onPause() {
        healthUi.removeCallbacks(updateService);
        OperitLink.setUiVisible(this, false);
        super.onPause();
    }

    private void styleSystemBars() {
        Window window = getWindow();
        window.setStatusBarColor(Color.rgb(7, 10, 24));
        window.setNavigationBarColor(Color.rgb(7, 10, 24));
        window.getDecorView().setSystemUiVisibility(0);
    }

    private View buildContent() {
        FrameLayout frame = new FrameLayout(this);
        frame.addView(new MoonlightBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(26), dp(20), dp(48));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        frame.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView eyebrow = label("RABBIT DEVICE LINK");
        root.addView(eyebrow);
        TextView title = text("月光守卫", 33, INK);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setLetterSpacing(-.025f);
        root.addView(title, topMargin(4));
        TextView intro = text("手机状态与睡眠守卫，都安静地待在这里。", 15, MUTED);
        root.addView(intro, topMargin(6));

        LinearLayout hero = card(true);
        LinearLayout topLine = new LinearLayout(this);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView deviceLabel = label("THIS PHONE");
        topLine.addView(deviceLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        connectionState = chip("等待连接", false);
        topLine.addView(connectionState);
        hero.addView(topLine, matchWrap());

        batteryMoon = new BatteryMoonView(this);
        LinearLayout.LayoutParams moonParams = new LinearLayout.LayoutParams(dp(176), dp(176));
        moonParams.gravity = Gravity.CENTER_HORIZONTAL;
        moonParams.topMargin = dp(8);
        hero.addView(batteryMoon, moonParams);
        lastUpdated = text("还没有上报", 13, SUBTLE);
        lastUpdated.setGravity(Gravity.CENTER);
        hero.addView(lastUpdated, topMargin(0));

        GridLayout metrics = new GridLayout(this);
        metrics.setColumnCount(2);
        metrics.setRowCount(2);
        chargingValue = metric(metrics, "充电", "读取中");
        temperatureValue = metric(metrics, "电池温度", "读取中");
        networkValue = metric(metrics, "网络", "读取中");
        screenValue = metric(metrics, "屏幕", "读取中");
        hero.addView(metrics, topMargin(18));
        root.addView(hero, topMargin(24));

        LinearLayout guardCard = card(false);
        LinearLayout guardHeader = new LinearLayout(this);
        guardHeader.setOrientation(LinearLayout.HORIZONTAL);
        guardHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView guardTitle = text("今晚的守卫", 20, INK);
        guardTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        guardHeader.addView(guardTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        guardStatus = chip("读取中", false);
        guardHeader.addView(guardStatus);
        guardCard.addView(guardHeader);
        guardDetail = text("正在同步守卫状态…", 14, MUTED);
        guardCard.addView(guardDetail, topMargin(12));

        serviceDetail = text("", 14, MINT);
        guardCard.addView(serviceDetail, topMargin(8));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button start = button("今晚开始", true);
        Button stop = button("结束守卫", false);
        start.setOnClickListener(view -> runAction(true));
        stop.setOnClickListener(view -> runAction(false));
        actions.addView(start, weighted());
        actions.addView(stop, weightedWithStartMargin());
        guardCard.addView(actions, topMargin(18));
        Button manualLock = button("立即锁屏", false);
        manualLock.setOnClickListener(view -> lockNow());
        guardCard.addView(manualLock, topMargin(8));
        root.addView(guardCard, topMargin(14));

        Button usage = button("查看应用使用时长", false);
        usage.setOnClickListener(view -> startActivity(new Intent(this, UsageActivity.class)));
        root.addView(usage, topMargin(14));

        TextView map = text("兔酱本体不申请无障碍。看屏幕与代操作均默认借道已开启的 Operit Access 插件（Shizuku 自动作备份）。", 13, MUTED);
        root.addView(map, topMargin(22));

        // ① Guard via Shizuku
        addSectionTitle(root, "① 睡眠守卫 · 用 Shizuku");
        LinearLayout guardSetup = card(false);
        guardSetup.addView(text("先在 Shizuku 里点启动，再回来拨开这个开关。到点后打开受限应用会被直接关掉。", 13, MUTED));
        shizukuSwitch = toggle("Shizuku 守卫", preferences.shizukuGuard());
        shizukuSwitch.setOnCheckedChangeListener((button, checked) -> toggleShizuku(checked));
        guardSetup.addView(shizukuSwitch, topMargin(12));
        shizukuDetail = text("", 13, MINT);
        guardSetup.addView(shizukuDetail, topMargin(4));
        lockScreen = toggle("回去睡觉后熄屏", preferences.lockScreen());
        lockScreen.setOnCheckedChangeListener((button, checked) -> preferences.setLockScreen(checked));
        guardSetup.addView(lockScreen, topMargin(12));
        Button admin = button("允许设备管理锁屏（熄屏要用）", false);
        admin.setOnClickListener(view -> requestDeviceAdmin());
        guardSetup.addView(admin, topMargin(8));
        Button background = button("打开应用后台设置", false);
        background.setOnClickListener(view -> startActivity(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
        guardSetup.addView(background, topMargin(8));
        root.addView(guardSetup, topMargin(10));

        // ② Screen via Access (Shizuku backup) or system projection
        addSectionTitle(root, "② 看屏幕 · Access 常驻（Shizuku 备份）");
        LinearLayout shareCard = card(false);
        projectionButton = button("开始共享屏幕", true);
        projectionButton.setOnClickListener(v -> toggleProjection());
        shareCard.addView(projectionButton);
        storagePermissionButton = button("允许读取临时截图（Access 看屏只需开一次）", false);
        storagePermissionButton.setOnClickListener(v -> openAllFilesAccessSettings());
        shareCard.addView(storagePermissionButton, topMargin(8));
        batteryExemptButton = button("一键开启后台免冻结（防 vivo 掉线）", false);
        batteryExemptButton.setOnClickListener(v -> requestIgnoreBatteryOptimizations());
        shareCard.addView(batteryExemptButton, topMargin(8));
        projectionDetail = text("", 13, MINT);
        shareCard.addView(projectionDetail, topMargin(8));
        shareCard.addView(text("每次看屏幕都会提示，临时图读完当场焚毁不进相册。默认走 Access 免弹窗常驻（锁屏暂停、解锁自动恢复），若 Access 异常自动切换 Shizuku 备份。", 13, MUTED), topMargin(6));
        root.addView(shareCard, topMargin(10));

        // ③ Controls via Operit accessibility provider or Shizuku
        addSectionTitle(root, "③ 帮你点手机 · 无障碍桥接");
        LinearLayout handsCard = card(false);
        handsDetail = text("", 14, MINT);
        handsCard.addView(handsDetail);
        handsCard.addView(text("已支持自动借道手机上开着的 Operit 无障碍插件（可直接点屏幕与输中文，无需再开兔酱帮手）。需要先开 ② 看屏幕。", 13, MUTED), topMargin(6));
        Button handsEnable = button("打开 Operit 无障碍插件", true);
        handsEnable.setOnClickListener(v -> {
            try {
                startActivity(new Intent().setClassName(OperitLink.PACKAGE, OperitLink.MAIN_ACTIVITY));
            } catch (RuntimeException missing) {
                toast("未找到 Operit 无障碍插件页面");
            }
        });
        handsCard.addView(handsEnable, topMargin(12));
        Button handsManual = button("去系统开启无障碍", false);
        handsManual.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
            catch (RuntimeException missing) { toast("请在手机设置中搜索无障碍"); }
        });
        handsCard.addView(handsManual, topMargin(8));
        root.addView(handsCard, topMargin(10));

        // ④ Floating rabbit
        addSectionTitle(root, "④ 悬浮兔子");
        LinearLayout orbCard = card(false);
        Switch orbSwitch = toggle("单击冒爱心，双击戳一戳，长按回窝", preferences.orbEnabled());
        orbSwitch.setOnCheckedChangeListener((button, checked) -> {
            preferences.setOrbEnabled(checked);
            FloatingRabbitService.sync(this, preferences);
            renderCompanions();
        });
        orbCard.addView(orbSwitch);
        orbDetail = text("", 13, MINT);
        orbCard.addView(orbDetail, topMargin(4));
        overlayPermission = button("允许悬浮窗", false);
        overlayPermission.setOnClickListener(v -> openOverlaySettings());
        orbCard.addView(overlayPermission, topMargin(10));
        root.addView(orbCard, topMargin(10));

        addSectionTitle(root, "受限应用");
        LinearLayout appsCard = card(false);
        TextView hint = text("到点后，勾选的应用会被守卫拦下。", 14, MUTED);
        appsCard.addView(hint);
        appList = new LinearLayout(this);
        appList.setOrientation(LinearLayout.VERTICAL);
        appsCard.addView(appList, topMargin(10));
        populateApps();
        Button saveApps = button("保存应用名单", true);
        saveApps.setOnClickListener(view -> saveApps());
        appsCard.addView(saveApps, topMargin(12));
        root.addView(appsCard, topMargin(10));

        addSectionTitle(root, "连接");
        LinearLayout connectionCard = card(false);
        serverUrl = input("https://sleep.example.com", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverUrl.setText(preferences.serverUrl());
        connectionCard.addView(serverUrl, matchWrap());
        deviceToken = input("设备令牌（ANDROID_DEVICE_TOKEN）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        deviceToken.setText(preferences.deviceToken());
        connectionCard.addView(deviceToken, topMargin(10));
        Button save = button("保存并测试连接", true);
        save.setOnClickListener(view -> saveAndTest());
        connectionCard.addView(save, topMargin(12));
        root.addView(connectionCard, topMargin(10));

        TextView footer = text("状态变化时上报 · 30 分钟轻量心跳 · 离线时沿用最近一次有效守卫状态\n兔酱睡眠守卫 v" + BuildConfig.VERSION_NAME, 12, SUBTLE);
        footer.setGravity(Gravity.CENTER);
        footer.setLineSpacing(dp(3), 1f);
        root.addView(footer, topMargin(24));

        renderLocal(DeviceStatusReader.read(this));
        renderCachedGuard();
        return frame;
    }

    private TextView metric(GridLayout grid, String name, String initial) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(13), dp(12), dp(13), dp(12));
        box.setBackground(glassDrawable(Color.argb(28, 228, 235, 255), Color.argb(28, 230, 236, 255), dp(15)));
        TextView label = text(name, 12, SUBTLE);
        label.setLetterSpacing(.04f);
        TextView value = text(initial, 16, INK);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(label);
        box.addView(value, topMargin(5));
        GridLayout.LayoutParams params = new GridLayout.LayoutParams();
        params.width = 0;
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
        params.setMargins(dp(4), dp(4), dp(4), dp(4));
        grid.addView(box, params);
        return value;
    }

    private void populateApps() {
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = getPackageManager().queryIntentActivities(launcher, 0);
        resolved.sort(Comparator.comparing(info -> info.loadLabel(getPackageManager()).toString(), String.CASE_INSENSITIVE_ORDER));
        Set<String> selected = preferences.blockedPackages();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo info : resolved) {
            String packageName = info.activityInfo.packageName;
            if (packageName.equals(getPackageName()) || !seen.add(packageName)) continue;
            CheckBox check = new CheckBox(this);
            check.setText(info.loadLabel(getPackageManager()) + "\n" + packageName);
            check.setTextColor(INK);
            check.setTextSize(14f);
            check.setButtonTintList(new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                    new int[]{ACCENT, Color.rgb(112, 124, 157)}));
            check.setChecked(selected.contains(packageName));
            check.setPadding(0, dp(5), 0, dp(5));
            appList.addView(check, matchWrap());
            appChoices.add(new AppChoice(packageName, check));
        }
    }

    private void saveApps() {
        // Keep saved packages that are temporarily absent from PackageManager's launcher
        // query instead of silently deleting them when the visible list is saved.
        Set<String> selected = new HashSet<>(preferences.blockedPackages());
        for (AppChoice choice : appChoices) {
            if (choice.checkBox.isChecked()) selected.add(choice.packageName);
            else selected.remove(choice.packageName);
        }
        preferences.saveBlockedPackages(selected);
        toast("已保存 " + selected.size() + " 个受限应用");
    }

    private void saveAndTest() {
        String url = serverUrl.getText().toString().trim().replaceAll("/+$", "");
        String token = deviceToken.getText().toString().trim();
        if (!url.startsWith("https://")) {
            toast("服务器地址必须是 HTTPS");
            return;
        }
        if (token.length() < 24) {
            toast("设备令牌太短，请复制完整值");
            return;
        }
        if (!url.equals(preferences.serverUrl()) || !token.equals(preferences.deviceToken())) {
            ProjectionService.stop();
            preferences.setScreenSharing(false);
        }
        preferences.saveConnection(url, token);
        FloatingRabbitService.sync(this, preferences);
        renderCompanions();
        connectionState.setText("连接中");
        api.reportDeviceStatus(DeviceStatusReader.read(this), result -> runOnUiThread(() -> {
            if (result.requestOk) {
                renderRemote(result);
                toast("连接成功，状态已上报");
                UsageSync.schedule(this, true);
            } else {
                connectionState.setText("连接失败");
                connectionState.setBackground(chipDrawable(false));
                lastUpdated.setText("连接失败 · " + result.error);
            }
        }));
    }

    private void refreshStatus() {
        DeviceStatusReader.Snapshot snapshot = DeviceStatusReader.read(this);
        renderLocal(snapshot);
        renderCachedGuard();
        if (!preferences.configured()) {
            connectionState.setText("等待配置");
            lastUpdated.setText("保存服务器连接后开始上报");
            return;
        }
        connectionState.setText("同步中");
        api.reportDeviceStatus(snapshot, result -> runOnUiThread(() -> {
            if (result.requestOk) renderRemote(result);
            else {
                connectionState.setText("暂时离线");
                connectionState.setBackground(chipDrawable(false));
                renderCachedGuard();
                updateLastReportedLabel();
            }
        }));
    }

    private void renderLocal(DeviceStatusReader.Snapshot value) {
        batteryMoon.setBattery(value.batteryLevel, value.charging);
        chargingValue.setText(value.charging ? "正在充电" : "未在充电");
        temperatureValue.setText(value.batteryTemperatureC == null
                ? "未知" : String.format(Locale.CHINA, "%.1f°C", value.batteryTemperatureC));
        networkValue.setText(value.networkConnected ? networkLabel(value.networkType) : "未连接");
        screenValue.setText(value.screenOn ? "亮着" : "已熄灭");
    }

    private void renderCachedGuard() {
        boolean active = preferences.cachedActive();
        guardActive = active;
        guardDetail.setText(active ? "今晚已拦截 " + preferences.attempts() + " 次" : "可用下方按钮手动开启");
        renderService();
    }

    private boolean canGuard() {
        return preferences.shizukuGuard() && ShizukuGuardService.running
                && ShizukuShell.ready() && UsageSync.hasAccess(this) && preferences.configured();
    }

    private void renderService() {
        boolean live = canGuard();
        guardStatus.setText(!guardActive ? "未开启" : live ? "守卫中" : "待连接");
        guardStatus.setBackground(chipDrawable(guardActive && live));
        serviceDetail.setTextColor(live ? MINT : Color.rgb(255, 197, 143));
        serviceDetail.setText(live ? "Shizuku 守卫就绪 · 不需要无障碍"
                : !preferences.shizukuGuard() ? "Shizuku 守卫未开启"
                : "暂不能自动拦截 · 请查看下方 ① 睡眠守卫的连接状态");
    }

    private void renderRemote(GuardApiClient.Result result) {
        connectionState.setText(result.deviceStatus != null && result.deviceStatus.online ? "在线" : "已连接");
        connectionState.setBackground(chipDrawable(true));
        if (result.deviceStatus != null && !result.deviceStatus.lastUpdatedAt.isEmpty()) {
            lastUpdated.setText("刚刚上报 · " + formatMoment(result.deviceStatus.lastUpdatedAt));
        } else {
            updateLastReportedLabel();
        }
        guardActive = result.active;
        renderService();
        if (result.active) {
            String end = formatEnd(result.endsAt);
            String unlock = result.unlocksRevoked ? "临时解锁已取消" : "临时解锁 " + result.unlockRequestCount + "/3";
            guardDetail.setText("已拦截 " + result.attempts + " 次 · " + unlock
                    + (end.isEmpty() ? "" : " · " + end + "结束"));
        } else {
            guardDetail.setText("可用下方按钮手动开启");
        }
    }

    private void updateLastReportedLabel() {
        long value = preferences.lastDeviceReport();
        if (value == 0) lastUpdated.setText("还没有成功上报");
        else lastUpdated.setText("最后上报 · " + relativeTime(value));
    }

    private void runAction(boolean start) {
        GuardApiClient.Callback callback = result -> runOnUiThread(() -> {
            if (result.requestOk) {
                renderRemote(result);
                toast(!start ? "守卫已结束" : canGuard()
                        ? "今晚的守卫已开启" : "守卫已登记，等待自动拦截就绪");
            } else {
                toast("操作失败：" + result.error);
            }
        });
        if (start) api.start(callback); else api.stop(callback);
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException error) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); }
            catch (RuntimeException missing) { toast("请在系统设置搜索「悬浮窗」，允许兔酱显示"); }
        }
    }

    private void openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException error) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (RuntimeException missing) { toast("请在系统设置搜索「所有文件访问权限」，允许兔酱"); }
        }
    }

    private void requestIgnoreBatteryOptimizations() {
        KeepAliveHelper.applyShizukuExemptions(this);
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException error) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (RuntimeException missing) { toast("请在系统设置电量里将兔酱设为允许后台高耗电"); }
        }
    }

    private void renderCompanions() {
        boolean allowed = Settings.canDrawOverlays(this);
        overlayPermission.setText(allowed ? "管理悬浮窗权限" : "允许悬浮窗");
        orbDetail.setText(!preferences.orbEnabled() ? "悬浮兔子已关闭"
                : !preferences.configured() ? "请先保存服务器连接"
                : OrbController.showing() ? "独立悬浮兔子已显示"
                : !allowed ? "点下方按钮，允许兔酱显示在其他应用上层" : "已获悬浮窗权限 · 暂未显示");
        boolean active = ProjectionService.running();
        boolean operitInstalled = OperitLink.installed(this);
        boolean needStoragePerm = Build.VERSION.SDK_INT >= 30 && operitInstalled && !OperitLink.storageReady();
        if (storagePermissionButton != null) {
            storagePermissionButton.setVisibility(needStoragePerm ? View.VISIBLE : View.GONE);
        }
        if (batteryExemptButton != null) {
            batteryExemptButton.setVisibility(KeepAliveHelper.ignoringBatteryOptimizations(this) ? View.GONE : View.VISIBLE);
        }
        projectionButton.setText(active ? "停止共享屏幕" : "开始共享屏幕");
        projectionButton.setEnabled(Build.VERSION.SDK_INT >= 30);
        String detailText;
        if (Build.VERSION.SDK_INT < 30) {
            detailText = "看屏幕需要 Android 11 或以上";
        } else if (active && ProjectionService.shellMode()) {
            detailText = "共享中（" + ProjectionService.channelLabel(this) + "）· 锁屏暂停，解锁恢复\n" + ProjectionService.detail();
        } else if (active) {
            detailText = "共享中（系统授权）· 熄屏结束\n" + ProjectionService.detail();
        } else if (OperitLink.canScreenshot(this)) {
            if (OperitLink.knownAccessibilityOff()) {
                detailText = ShizukuShell.granted()
                        ? "没开 · Access 无障碍未开启，点开始将暂走 Shizuku 备份"
                        : "没开 · 请先保持 Access 插件的无障碍开关开启";
            } else {
                detailText = "没开 · 点上面按钮开始，默认走 Access 免弹窗常驻"
                        + (ShizukuShell.granted() ? "（Shizuku 自动备份）" : "");
            }
        } else if (needStoragePerm) {
            detailText = "没开 · 先点上面「允许读取临时截图」给一次权限，即可用 Access 免弹窗常驻看屏";
        } else if (ShizukuShell.granted()) {
            detailText = "没开 · 未检测到 Access 插件，点开始将走 Shizuku 备份免弹窗";
        } else {
            detailText = "没开 · 点上面按钮开始";
        }
        projectionDetail.setText(detailText);
    }

    private void toggleProjection() {
        if (ProjectionService.running()) {
            preferences.setShellSharing(false);
            ProjectionService.stop();
            renderCompanions();
            return;
        }
        if (!preferences.configured()) { toast("请先保存服务器连接"); return; }
        if (Build.VERSION.SDK_INT >= 30) {
            if (OperitLink.installed(this) && !OperitLink.storageReady()) {
                toast("Access 免弹窗看屏只需给兔酱开一次文件权限，开完返回再点开始即可");
                openAllFilesAccessSettings();
                return;
            }
            if (OperitLink.canScreenshot(this)) {
                if (OperitLink.knownAccessibilityOff() && !ShizukuShell.granted()) {
                    toast("请先确认 Operit Access 插件的无障碍开关已开启");
                    return;
                }
                try {
                    ProjectionService.startShell(this);
                    projectionButton.postDelayed(this::renderCompanions, 600);
                    return;
                } catch (RuntimeException error) { /* fall back below */ }
            } else if (ShizukuShell.granted()) {
                try {
                    ProjectionService.startShell(this);
                    projectionButton.postDelayed(this::renderCompanions, 600);
                    return;
                } catch (RuntimeException error) { /* fall back to the system consent below */ }
            }
        }
        try {
            startActivityForResult(getSystemService(MediaProjectionManager.class)
                    .createScreenCaptureIntent(), CONSENT);
        } catch (RuntimeException error) { toast("系统暂时无法启动屏幕共享"); }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != CONSENT || resultCode != RESULT_OK || data == null) return;
        try { ProjectionService.start(this, data); }
        catch (RuntimeException error) { toast("启动系统共享失败，请重试"); }
    }

    private void renderHands() {
        if (handsDetail == null) return;
        boolean ready = OperitLink.installed(this) && OperitLink.ready();
        String state = OperitLink.state(this, ready);
        if (!ready) state += ShizukuShell.ready() ? "\n备用：Shizuku 可用" : "\n备用：Shizuku 未连接";
        if (!ProjectionService.running()) state += "\n系统共享未开启";
        handsDetail.setText(state);
        handsDetail.setTextColor(ready ? MINT : Color.rgb(255, 197, 143));
    }

    private Switch toggle(String label, boolean checked) {
        Switch value = new Switch(this);
        value.setText(label);
        value.setTextColor(INK);
        value.setTextSize(15f);
        value.setChecked(checked);
        value.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{MINT, Color.rgb(117, 128, 158)}));
        value.setTrackTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{Color.argb(110, 128, 236, 213), Color.argb(75, 117, 128, 158)}));
        return value;
    }

    private void toggleShizuku(boolean enabled) {
        if (!enabled) {
            ShizukuGuardService.stop(this);
            renderShizuku();
            return;
        }
        if (!ShizukuShell.running()) {
            toast("先打开 Shizuku 并启动它，再回来打开这个开关");
            shizukuSwitch.setChecked(false);
            return;
        }
        if (!ShizukuShell.granted()) {
            try {
                rikka.shizuku.Shizuku.requestPermission(2104);
            } catch (Throwable error) {
                toast("Shizuku 版本太旧或不可用");
                shizukuSwitch.setChecked(false);
            }
            return;
        }
        ShizukuGuardService.start(this);
        renderShizuku();
    }

    private void renderShizuku() {
        if (shizukuDetail == null) return;
        if (!preferences.shizukuGuard()) {
            shizukuDetail.setText("未开启 · " + ShizukuShell.state());
        } else {
            shizukuDetail.setText((ShizukuGuardService.running ? "守卫服务运行中" : "守卫服务未运行")
                    + " · Shizuku " + ShizukuShell.state()
                    + (UsageSync.hasAccess(this) ? "" : " · 缺使用情况访问权限"));
        }
    }

    // User action only; independent of accessibility, guard state and network.
    private void lockNow() {
        try {
            DevicePolicyManager policy = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(this, GuardDeviceAdminReceiver.class);
            if (policy == null || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)) {
                toast("系统不支持设备管理锁屏");
            } else if (!policy.isAdminActive(admin)) {
                toast("授权后请再点一次立即锁屏");
                requestDeviceAdmin();
            } else {
                policy.lockNow();
            }
        } catch (RuntimeException unavailable) {
            toast("系统未允许锁屏，请检查设备管理锁屏权限");
        }
    }

    private void requestDeviceAdmin() {
        ComponentName component = new ComponentName(this, GuardDeviceAdminReceiver.class);
        DevicePolicyManager policy = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        if (policy != null && policy.isAdminActive(component)) {
            toast("设备管理锁屏权限已经开启");
            return;
        }
        Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component);
        intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "仅在你点击“立即锁屏”或“回去睡觉”时锁定屏幕。");
        startActivity(intent);
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2103);
        }
    }

    private String formatEnd(String value) {
        if (value == null || value.isEmpty()) return "";
        try {
            return DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value));
        } catch (Exception ignored) {
            return "";
        }
    }

    private String formatMoment(String value) {
        try {
            return DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value));
        } catch (Exception ignored) {
            return "刚刚";
        }
    }

    private String relativeTime(long millis) {
        long minutes = Math.max(0, Duration.ofMillis(System.currentTimeMillis() - millis).toMinutes());
        if (minutes == 0) return "刚刚";
        if (minutes < 60) return minutes + " 分钟前";
        return (minutes / 60) + " 小时前";
    }

    private String networkLabel(String type) {
        if ("wifi".equals(type)) return "Wi-Fi";
        if ("cellular".equals(type)) return "移动网络";
        if ("ethernet".equals(type)) return "有线网络";
        if ("vpn".equals(type)) return "VPN";
        return "已连接";
    }

    private void addSectionTitle(LinearLayout root, String value) {
        TextView heading = text(value, 13, Color.rgb(191, 202, 234));
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setLetterSpacing(.1f);
        root.addView(heading, topMargin(24));
    }

    private LinearLayout card(boolean hero) {
        LinearLayout value = new LinearLayout(this);
        value.setOrientation(LinearLayout.VERTICAL);
        value.setPadding(dp(hero ? 18 : 17), dp(hero ? 18 : 17), dp(hero ? 18 : 17), dp(hero ? 20 : 17));
        value.setBackground(glassDrawable(
                hero ? Color.argb(96, 41, 49, 87) : Color.argb(76, 35, 42, 70),
                hero ? Color.argb(84, 202, 215, 255) : Color.argb(52, 211, 220, 255),
                dp(hero ? 26 : 21)));
        value.setElevation(dp(hero ? 10 : 5));
        return value;
    }

    private TextView label(String value) {
        TextView label = text(value, 11, Color.rgb(180, 194, 232));
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setLetterSpacing(.16f);
        return label;
    }

    private TextView chip(String value, boolean positive) {
        TextView chip = text(value, 12, positive ? MINT : Color.rgb(205, 211, 234));
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(11), dp(6), dp(11), dp(6));
        chip.setBackground(chipDrawable(positive));
        return chip;
    }

    private GradientDrawable chipDrawable(boolean positive) {
        return glassDrawable(
                positive ? Color.argb(42, 128, 236, 213) : Color.argb(36, 202, 211, 239),
                positive ? Color.argb(100, 128, 236, 213) : Color.argb(55, 210, 220, 248),
                dp(30));
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setFontFeatureSettings("kern");
        return view;
    }

    private EditText input(String hint, int inputType) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setHintTextColor(Color.rgb(118, 132, 169));
        field.setTextColor(INK);
        field.setInputType(inputType);
        field.setSingleLine(true);
        field.setTextSize(14f);
        field.setPadding(dp(14), dp(13), dp(14), dp(13));
        field.setBackground(glassDrawable(Color.argb(35, 224, 231, 255), Color.argb(42, 220, 228, 255), dp(13)));
        return field;
    }

    private Button button(String label, boolean primary) {
        Button value = new Button(this);
        value.setText(label);
        value.setAllCaps(false);
        value.setTextSize(14f);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        value.setTextColor(primary ? Color.rgb(16, 18, 35) : INK);
        value.setMinHeight(dp(50));
        GradientDrawable shape = glassDrawable(
                primary ? Color.rgb(178, 165, 255) : Color.argb(24, 225, 232, 255),
                primary ? Color.rgb(200, 192, 255) : Color.argb(54, 224, 231, 255),
                dp(14));
        value.setBackground(new RippleDrawable(
                ColorStateList.valueOf(Color.argb(45, 255, 255, 255)), shape, null));
        value.setStateListAnimator(null);
        return value;
    }

    private GradientDrawable glassDrawable(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int margin) {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(margin);
        return params;
    }

    private LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private LinearLayout.LayoutParams weightedWithStartMargin() {
        LinearLayout.LayoutParams params = weighted();
        params.leftMargin = dp(9);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static final class AppChoice {
        final String packageName;
        final CheckBox checkBox;

        AppChoice(String packageName, CheckBox checkBox) {
            this.packageName = packageName;
            this.checkBox = checkBox;
        }
    }
}
