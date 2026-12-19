package com.rabbit.sleepguard.hands;

import android.content.Context;
import android.content.SharedPreferences;
import com.rabbit.sleepguard.HandsSettings;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Local transitions only, never store the list of services, window names or user content. */
final class HandsHistory {
    private static SharedPreferences log(Context context) {
        return context.getSharedPreferences("hands_state", Context.MODE_PRIVATE);
    }

    static Boolean sample(Context context) {
        Boolean on = HandsSettings.listed(context);
        if (on == null) return null;
        SharedPreferences p = log(context);
        if (!p.contains("enabled") || on != p.getBoolean("enabled", false)) {
            boolean first = !p.contains("enabled");
            p.edit().putBoolean("enabled", on).apply();
            record(context, (first ? "首次观察：开关" : "观察到开关变为") + (on ? "开" : "关"));
        }
        return on;
    }

    static void record(Context context, String event) {
        SharedPreferences p = log(context);
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        String[] lines = p.getString("events", "").split("\\n");
        StringBuilder out = new StringBuilder(stamp).append("  ").append(event);
        for (int i = 0; i < Math.min(7, lines.length); i++)
            if (!lines[i].isEmpty()) out.append('\n').append(lines[i]);
        p.edit().putString("events", out.toString()).apply();
    }

    static String events(Context context) { return log(context).getString("events", ""); }
}
