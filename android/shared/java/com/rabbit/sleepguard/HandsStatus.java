package com.rabbit.sleepguard;

/** No device state is modified. Null means the system did not allow us to read the list. */
public final class HandsStatus {
    private HandsStatus() {}
    public static final String PACKAGE = "com.rabbit.sleepguard.hands";
    private static final String SHORT = PACKAGE + "/.HandsAccessibilityService";
    private static final String FULL = PACKAGE + "/" + PACKAGE + ".HandsAccessibilityService";

    public static boolean listed(String list) {
        if (list == null) return false;
        for (String entry : list.split(":")) {
            if (SHORT.equals(entry) || FULL.equals(entry)) return true;
        }
        return false;
    }

    public static String describe(Boolean listed, boolean linked, boolean connected) {
        if (connected && Boolean.FALSE.equals(listed)) return "服务仍连接，但开关已关";
        if (connected) return "无障碍已连接";
        if (Boolean.FALSE.equals(listed)) return "无障碍未开启";
        if (listed == null) return "开关状态未知，未确认连接";
        if (!linked) return "开关已开，兔酱还没连上帮手";
        return "开关已开，系统尚未连接无障碍服务";
    }
}
