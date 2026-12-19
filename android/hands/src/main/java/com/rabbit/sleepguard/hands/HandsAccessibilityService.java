package com.rabbit.sleepguard.hands;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;
import com.rabbit.sleepguard.PhoneOperator;

public final class HandsAccessibilityService extends AccessibilityService implements PhoneOperator.WindowHint {
    static volatile HandsAccessibilityService instance;
    private String windowPackage = "", windowClass = "";
    private int windowId = -1;
    private long since;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        since = android.os.SystemClock.elapsedRealtime();
        HandsHistory.sample(this);
        HandsHistory.record(this, "服务已连接");
    }

    // A window-state event may also describe a dialog. Do not treat it as a verified Activity.
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        windowPackage = event.getPackageName() == null ? "" : event.getPackageName().toString();
        windowClass = event.getClassName() == null ? "" : event.getClassName().toString();
        windowId = event.getWindowId();
    }

    @Override public String windowFor(String pkg, int id) {
        return !pkg.isEmpty() && id >= 0 && id == windowId && pkg.equals(windowPackage) ? windowClass : "";
    }

    @Override public void onInterrupt() { HandsService.cancelAll(); }

    private void disconnected() {
        if (instance != this) return;
        instance = null;
        windowPackage = windowClass = "";
        windowId = -1;
        HandsService.cancelAll();
        HandsHistory.sample(this);
        HandsHistory.record(this, "已断开 · 连接了 " + (android.os.SystemClock.elapsedRealtime() - since) + " ms");
    }

    @Override public boolean onUnbind(Intent intent) {
        disconnected();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        disconnected();
        super.onDestroy();
    }
}
