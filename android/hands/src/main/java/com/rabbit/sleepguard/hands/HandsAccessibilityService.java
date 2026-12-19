package com.rabbit.sleepguard.hands;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/** Holds nothing but the system connection. All work is driven by HandsService. */
public final class HandsAccessibilityService extends AccessibilityService {
    static volatile HandsAccessibilityService instance;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        HandsService.cancelAll();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        HandsService.cancelAll();
        super.onDestroy();
    }
}
