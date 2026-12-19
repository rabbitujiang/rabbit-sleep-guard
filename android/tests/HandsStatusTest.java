import com.rabbit.sleepguard.HandsStatus;

public final class HandsStatusTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected helper state");
    }
    public static void main(String[] args) {
        String p = HandsStatus.PACKAGE;
        String shortName = p + "/.HandsAccessibilityService";
        String longName = p + "/" + p + ".HandsAccessibilityService";
        check(HandsStatus.listed("other/.Service:" + shortName));
        check(HandsStatus.listed(longName + ":other/.Service"));
        check(!HandsStatus.listed(p + "/.OtherService"));
        check(!HandsStatus.listed("fake." + longName));
        check(!HandsStatus.listed(shortName + "Test"));
        check(!HandsStatus.listed(null));
        check(!HandsStatus.listed(""));
        check(HandsStatus.describe(false, true, false).equals("无障碍未开启"));
        check(HandsStatus.describe(true, false, false).contains("兔酱还没连上"));
        check(HandsStatus.describe(true, true, false).contains("尚未连接"));
        check(HandsStatus.describe(true, true, true).equals("无障碍已连接"));
        check(HandsStatus.describe(false, true, true).contains("开关已关"));
        check(HandsStatus.describe(null, true, false).contains("未知"));
        System.out.println("HandsStatusTest OK");
    }
}
