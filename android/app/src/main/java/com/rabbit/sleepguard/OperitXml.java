package com.rabbit.sleepguard;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser and query helpers for the UI hierarchy XML produced by
 * com.ai.assistance.operit.provider.UIAccessibilityService.
 */
public final class OperitXml {
    private static final Pattern BOUNDS = Pattern.compile(
            "\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\]\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\]");

    private OperitXml() {}

    public static final class Node {
        public final String cls;
        public final String pkg;
        public final String desc;
        public final String text;
        public final String viewId;
        public final String rawBounds;
        public final int left, top, right, bottom;
        public final boolean hasBounds;
        public final boolean clickable;
        public final boolean focused;
        public final Node parent;
        public final List<Node> children = new ArrayList<>();

        Node(String cls, String pkg, String desc, String text, String viewId,
             String rawBounds, boolean clickable, boolean focused, Node parent) {
            this.cls = cls == null ? "" : cls;
            this.pkg = pkg == null ? "" : pkg;
            this.desc = desc == null ? "" : desc;
            this.text = text == null ? "" : text;
            this.viewId = viewId == null ? "" : viewId;
            this.rawBounds = rawBounds == null ? "" : rawBounds;
            this.clickable = clickable;
            this.focused = focused;
            this.parent = parent;
            int[] b = parseBounds(this.rawBounds);
            if (b != null) {
                this.left = b[0];
                this.top = b[1];
                this.right = b[2];
                this.bottom = b[3];
                this.hasBounds = b[2] > b[0] && b[3] > b[1];
            } else {
                this.left = this.top = this.right = this.bottom = 0;
                this.hasBounds = false;
            }
        }

        public int width() { return right - left; }
        public int height() { return bottom - top; }
        public int centerX() { return (left + right) / 2; }
        public int centerY() { return (top + bottom) / 2; }
        public long area() { return Math.max(0L, (long) width()) * Math.max(0L, (long) height()); }

        public boolean contains(int x, int y) {
            return hasBounds && x >= left && x < right && y >= top && y < bottom;
        }

        public String label() {
            String t = text.trim();
            if (!t.isEmpty()) return t;
            return desc.trim();
        }

        public boolean isInput() {
            return cls.contains("EditText") || cls.contains("AutoCompleteTextView");
        }

        public boolean isCheckable() {
            return cls.contains("Switch") || cls.contains("Toggle")
                    || cls.contains("CheckBox") || cls.contains("RadioButton")
                    || cls.contains("CheckedTextView");
        }

        public boolean isScrollable() {
            return cls.contains("ScrollView") || cls.contains("RecyclerView")
                    || cls.contains("ListView") || cls.contains("ViewPager")
                    || cls.contains("GridView");
        }
    }

    public static int[] parseBounds(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        Matcher m = BOUNDS.matcher(raw);
        if (!m.find()) return null;
        try {
            return new int[]{
                    Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)),
                    Integer.parseInt(m.group(4))
            };
        } catch (NumberFormatException bad) {
            return null;
        }
    }

    public static Node parse(String xml) {
        if (xml == null || xml.trim().isEmpty()) return null;
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            try {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            } catch (Exception ignored) { }
            SAXParser parser = factory.newSAXParser();
            final Node[] rootHolder = new Node[1];
            final Deque<Node> stack = new ArrayDeque<>();
            parser.parse(new InputSource(new StringReader(xml)), new DefaultHandler() {
                @Override
                public void startElement(String uri, String localName, String qName, Attributes attrs) {
                    String tag = qName != null && !qName.isEmpty() ? qName : localName;
                    if (!"node".equals(tag)) return;
                    Node parent = stack.peek();
                    Node node = new Node(
                            attrs.getValue("class"),
                            attrs.getValue("package"),
                            attrs.getValue("content-desc"),
                            attrs.getValue("text"),
                            attrs.getValue("resource-id"),
                            attrs.getValue("bounds"),
                            "true".equalsIgnoreCase(attrs.getValue("clickable")),
                            "true".equalsIgnoreCase(attrs.getValue("focused")),
                            parent
                    );
                    if (parent != null) parent.children.add(node);
                    else if (rootHolder[0] == null) rootHolder[0] = node;
                    stack.push(node);
                }

                @Override
                public void endElement(String uri, String localName, String qName) {
                    String tag = qName != null && !qName.isEmpty() ? qName : localName;
                    if ("node".equals(tag) && !stack.isEmpty()) stack.pop();
                }
            });
            return rootHolder[0];
        } catch (Exception bad) {
            return null;
        }
    }

    public static String mergedLabel(Node node) {
        StringBuilder sb = new StringBuilder();
        mergeInto(node, sb, 0);
        String out = sb.toString().trim();
        return out.length() <= 60 ? out : out.substring(0, 60) + "…";
    }

    private static void mergeInto(Node node, StringBuilder sb, int depth) {
        if (node == null || depth > 8 || sb.length() > 60) return;
        for (Node child : node.children) {
            String l = child.label();
            if (!l.isEmpty()) sb.append(l).append(' ');
            else mergeInto(child, sb, depth + 1);
        }
    }

    public static Node findText(Node root, String text, boolean fullyVisible, int screenW, int screenH) {
        if (root == null || text == null || text.trim().isEmpty()) return null;
        String wanted = text.toLowerCase(Locale.ROOT).trim();
        Node[] best = new Node[2];
        searchText(root, wanted, fullyVisible, screenW, screenH, best, 0);
        return best[0] != null ? best[0] : best[1];
    }

    private static void searchText(Node node, String wanted, boolean fully, int screenW, int screenH,
                                   Node[] best, int depth) {
        if (node == null || depth > 45 || best[0] != null) return;
        String label = node.label().toLowerCase(Locale.ROOT);
        if (!label.isEmpty() && label.contains(wanted) && node.hasBounds) {
            boolean inside = !fully || (node.top >= 0 && node.bottom <= screenH && node.left >= 0 && node.right <= screenW);
            int ix1 = Math.max(0, node.left), iy1 = Math.max(0, node.top);
            int ix2 = Math.min(screenW, node.right), iy2 = Math.min(screenH, node.bottom);
            if (inside && ix2 > ix1 && iy2 > iy1) {
                if (label.equals(wanted)) best[0] = node;
                else if (best[1] == null) best[1] = node;
            }
        }
        for (Node child : node.children) searchText(child, wanted, fully, screenW, screenH, best, depth + 1);
    }

    public static Node resolveRef(Node root, String viewId, int px, int py) {
        if (root == null || viewId == null || viewId.isEmpty()) return null;
        List<Node> hits = new ArrayList<>();
        collectByViewIdAt(root, viewId, px, py, hits, 0);
        if (hits.size() != 1) return null;
        return hits.get(0);
    }

    private static void collectByViewIdAt(Node node, String viewId, int px, int py, List<Node> out, int depth) {
        if (node == null || depth > 45) return;
        if (viewId.equals(node.viewId) && node.contains(px, py)) out.add(node);
        for (Node child : node.children) collectByViewIdAt(child, viewId, px, py, out, depth + 1);
    }

    public static Node deepestInputAt(Node root, int px, int py) {
        List<Node> inputs = new ArrayList<>();
        collectInputs(root, inputs, 0);
        Node best = null;
        for (Node n : inputs) {
            if (!n.contains(px, py)) continue;
            if (best == null || n.area() < best.area()) best = n;
        }
        return best;
    }

    public static void collectInputs(Node node, List<Node> out, int depth) {
        if (node == null || depth > 45 || out.size() > 30) return;
        if (node.isInput() && node.hasBounds) out.add(node);
        for (Node child : node.children) collectInputs(child, out, depth + 1);
    }

    /**
     * Ordered candidate rawBounds IDs for Operit's setTextOnNode(nodeBoundsId, text).
     * Handles soft-keyboard popups that shift the tapped input field upward after focus.
     */
    public static List<String> inputCandidates(Node root, String focusedBoundsId, String rememberedViewId,
                                               Integer px, Integer py, int screenW, int screenH) {
        Set<String> ordered = new LinkedHashSet<>();
        if (focusedBoundsId != null && !focusedBoundsId.isEmpty()) {
            ordered.add(focusedBoundsId);
        }
        if (root != null) {
            List<Node> focusedInputs = new ArrayList<>();
            List<Node> focusedAny = new ArrayList<>();
            List<Node> byViewId = new ArrayList<>();
            List<Node> allInputs = new ArrayList<>();
            List<Node> containing = new ArrayList<>();
            long maxContainerArea = (long) screenW * (long) screenH * 3L / 5L;
            walkForCandidates(root, rememberedViewId, px, py, maxContainerArea,
                    focusedInputs, focusedAny, byViewId, allInputs, containing, 0);

            for (Node n : focusedInputs) addRaw(ordered, n);
            for (Node n : focusedAny) addRaw(ordered, n);
            for (Node n : byViewId) addRaw(ordered, n);
            if (px != null && py != null) {
                containing.sort(Comparator.comparingLong(Node::area));
                int limit = Math.min(5, containing.size());
                for (int i = 0; i < limit; i++) addRaw(ordered, containing.get(i));
            }
            if (allInputs.size() == 1) {
                addRaw(ordered, allInputs.get(0));
                if (px == null || py == null) addRaw(ordered, root);
            } else if ((px == null || py == null) && ordered.isEmpty()) {
                addRaw(ordered, root);
            }
        }
        return new ArrayList<>(ordered);
    }

    private static void addRaw(Set<String> set, Node n) {
        if (n != null && !n.rawBounds.isEmpty()) set.add(n.rawBounds);
    }

    private static void walkForCandidates(Node node, String viewId, Integer px, Integer py, long maxArea,
                                          List<Node> focusedInputs, List<Node> focusedAny,
                                          List<Node> byViewId, List<Node> allInputs,
                                          List<Node> containing, int depth) {
        if (node == null || depth > 45) return;
        if (node.hasBounds) {
            if (node.isInput()) allInputs.add(node);
            if (node.focused) {
                if (node.isInput()) focusedInputs.add(node);
                else focusedAny.add(node);
            }
            if (viewId != null && !viewId.isEmpty() && viewId.equals(node.viewId)) {
                byViewId.add(node);
            }
            if (px != null && py != null && node.contains(px, py) && (node.isInput() || node.area() <= maxArea)) {
                containing.add(node);
            }
        }
        for (Node child : node.children) {
            walkForCandidates(child, viewId, px, py, maxArea,
                    focusedInputs, focusedAny, byViewId, allInputs, containing, depth + 1);
        }
    }

    public static Node findByRawBounds(Node node, String rawBounds, int depth) {
        if (node == null || rawBounds == null || rawBounds.isEmpty() || depth > 45) return null;
        if (rawBounds.equals(node.rawBounds)) return node;
        for (Node child : node.children) {
            Node hit = findByRawBounds(child, rawBounds, depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    public static String signature(Node root) {
        if (root == null) return "";
        StringBuilder sb = new StringBuilder();
        sign(root, sb, 0);
        return sb.toString();
    }

    private static void sign(Node node, StringBuilder sb, int depth) {
        if (node == null || depth > 40 || sb.length() > 4000) return;
        String l = node.label();
        if (!l.isEmpty() && node.hasBounds) sb.append(l).append('@').append(node.top).append(';');
        for (Node child : node.children) sign(child, sb, depth + 1);
    }
}
