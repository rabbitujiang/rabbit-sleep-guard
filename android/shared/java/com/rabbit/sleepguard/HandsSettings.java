package com.rabbit.sleepguard;

import android.content.Context;
import android.provider.Settings;

public final class HandsSettings {
    private HandsSettings() {}
    public static Boolean listed(Context context) {
        try {
            return HandsStatus.listed(Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
