import com.rabbit.sleepguard.OperitXml;
import java.util.List;

public final class OperitXmlTest {
    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError("OperitXmlTest failed: " + msg);
    }

    public static void main(String[] args) {
        String xml = "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
                + "<node class=\"android.widget.FrameLayout\" package=\"com.tencent.mm\" content-desc=\"\" text=\"\" resource-id=\"\" bounds=\"[0,0][1080,2400]\" clickable=\"false\" focused=\"false\">"
                + "  <node class=\"android.widget.LinearLayout\" package=\"com.tencent.mm\" content-desc=\"\" text=\"\" resource-id=\"com.tencent.mm:id/row\" bounds=\"[0,200][1080,360]\" clickable=\"true\" focused=\"false\">"
                + "    <node class=\"android.widget.TextView\" package=\"com.tencent.mm\" content-desc=\"\" text=\"火炙焦糖三文鱼\" resource-id=\"\" bounds=\"[40,220][500,340]\" clickable=\"false\" focused=\"false\" />"
                + "  </node>"
                + "  <node class=\"android.widget.EditText\" package=\"com.tencent.mm\" content-desc=\"\" text=\"旧字\" resource-id=\"com.tencent.mm:id/input\" bounds=\"[40,1200][900,1320]\" clickable=\"true\" focused=\"true\" />"
                + "  <node class=\"android.widget.Button\" package=\"com.tencent.mm\" content-desc=\"\" text=\"发送\" resource-id=\"com.tencent.mm:id/send\" bounds=\"[920,1200][1050,1320]\" clickable=\"true\" focused=\"false\" />"
                + "  <node class=\"android.widget.TextView\" package=\"com.tencent.mm\" content-desc=\"\" text=\"半截标题\" resource-id=\"\" bounds=\"[0,-40][1080,60]\" clickable=\"false\" focused=\"false\" />"
                + "</node>";

        OperitXml.Node root = OperitXml.parse(xml);
        check(root != null, "root parsed");
        check("com.tencent.mm".equals(root.pkg), "root package");
        check(root.children.size() == 4, "4 children");

        // Merged label on clickable row
        String merged = OperitXml.mergedLabel(root.children.get(0));
        check("火炙焦糖三文鱼".equals(merged), "merged label: " + merged);

        // Negative bounds parsed & partial vs full visibility
        OperitXml.Node partial = OperitXml.findText(root, "半截标题", false, 1080, 2400);
        check(partial != null && partial.top == -40, "negative top parsed");
        check(OperitXml.findText(root, "半截标题", true, 1080, 2400) == null, "not fully visible");

        // resolveRef safety check
        check(OperitXml.resolveRef(root, "com.tencent.mm:id/send", 980, 1260) != null, "resolveRef hit");
        check(OperitXml.resolveRef(root, "com.tencent.mm:id/send", 100, 250) == null, "resolveRef wrong coords");

        // Soft keyboard shifted input: tapped at (300, 2200), after keyboard popup focused input moved to [40,1200][900,1320]
        List<String> candidates = OperitXml.inputCandidates(
                root, "[40,1200][900,1320]", "com.tencent.mm:id/input", 300, 2200, 1080, 2400);
        check(!candidates.isEmpty() && "[40,1200][900,1320]".equals(candidates.get(0)), "focused shifted input first");

        System.out.println("OperitXmlTest OK");
    }
}
