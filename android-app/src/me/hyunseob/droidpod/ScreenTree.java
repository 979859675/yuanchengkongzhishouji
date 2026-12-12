package me.hyunseob.droidpod;

import android.graphics.Rect;
import android.os.SystemClock;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The tree a client reads: how one accessibility node is described, which
 * nodes of a window become lines, and how a line is written. It reads nodes
 * and nothing else; windows, node ids and Sensitive App Guard's decisions
 * stay in {@link PhoneAccessibilityService}.
 */
final class ScreenTree {
    private ScreenTree() {
    }

    private static final int MAX_DEPTH = 60;

    // ---------------------------------------------------------------- small helpers

    static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    static String shortClass(CharSequence cls) {
        String c = cls == null ? "" : cls.toString();
        int dot = c.lastIndexOf('.');
        if (dot >= 0) c = c.substring(dot + 1);
        return c.isEmpty() ? "View" : c;
    }

    static String shortResId(String resId) {
        if (resId == null) return "";
        int slash = resId.indexOf('/');
        return slash >= 0 ? resId.substring(slash + 1) : resId;
    }

    static JSONArray boundsJson(Rect r) {
        JSONArray a = new JSONArray();
        a.put(r.left);
        a.put(r.top);
        a.put(r.right);
        a.put(r.bottom);
        return a;
    }

    // ---------------------------------------------------------------- node model

    static boolean isPasswordNode(AccessibilityNodeInfo n) {
        if (n.isPassword()) return true;
        int t = n.getInputType();
        int cls = t & InputType.TYPE_MASK_CLASS;
        int var = t & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return var == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) {
            return var == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    /** Hint text is a placeholder, never content. */
    static boolean showsHint(AccessibilityNodeInfo n, String raw) {
        if (n.isShowingHintText()) return true;
        if (!n.isEditable() || raw.isEmpty()) return false;
        return raw.equals(str(n.getHintText()));
    }

    /** The text a node really holds: empty while it shows its hint. Do not use on password nodes. */
    static String realText(AccessibilityNodeInfo n) {
        CharSequence cs = n.getText();
        String raw = cs == null ? "" : cs.toString();
        return showsHint(n, raw.trim()) ? "" : raw;
    }

    /** One accessibility node, described once so the tree, selectors and fingerprints agree. */
    static final class N {
        AccessibilityNodeInfo node;
        final List<N> kids = new ArrayList<>(2);
        final Rect b = new Rect();
        String text = "";
        String desc = "";
        String hint = "";
        String cls = "";
        String resId = "";
        boolean clickable, longClickable, editable, scrollable, checkable, checked;
        boolean focused, selected, enabled, password, hasValue;
        /** Folded into a clickable ancestor's line. */
        boolean consumed;
        /** Survives into the tree as a line of its own. */
        boolean keep;
        /** Its text was left out: it belongs to a protected app's notification. */
        boolean hidden;
        List<String> merged;
        int order;

        boolean interactive() {
            return clickable || longClickable || editable || scrollable || checkable;
        }

        boolean labeled() {
            return !text.isEmpty() || !desc.isEmpty() || !hint.isEmpty() || merged != null;
        }
    }

    static N describe(AccessibilityNodeInfo node) {
        N n = new N();
        n.node = node;
        node.getBoundsInScreen(n.b);
        n.cls = shortClass(node.getClassName());
        n.resId = shortResId(node.getViewIdResourceName());
        n.clickable = node.isClickable();
        n.longClickable = node.isLongClickable();
        n.editable = node.isEditable();
        n.scrollable = node.isScrollable();
        n.checkable = node.isCheckable();
        n.checked = node.isChecked();
        n.focused = node.isFocused();
        n.selected = node.isSelected();
        n.enabled = node.isEnabled();
        n.password = isPasswordNode(node);

        String raw = str(node.getText());
        String hint = str(node.getHintText());
        if (showsHint(node, raw)) {
            n.hint = hint.isEmpty() ? raw : hint;
            raw = "";
        } else if (raw.isEmpty()) {
            n.hint = hint;
        }
        if (n.password) {
            // Never read a password back, not even its length.
            n.hasValue = !raw.isEmpty();
            raw = "";
        }
        String desc = str(node.getContentDescription());
        if (PhoneAccessibilityService.isProtectedText(node, raw)
                || PhoneAccessibilityService.isProtectedText(node, desc)
                || PhoneAccessibilityService.isProtectedText(node, n.hint)) {
            // One field gives the row away as a protected app's: none of it is read.
            n.hidden = true;
            n.hint = "";
            return n;
        }
        n.text = PhoneAccessibilityService.ownSafe(node, raw);
        n.hint = PhoneAccessibilityService.ownSafe(node, n.hint);
        n.desc = PhoneAccessibilityService.ownSafe(node, desc);
        return n;
    }

    // ---------------------------------------------------------------- which nodes become lines

    /** Breadth-first, so a visit cap thins every subtree instead of dropping the last ones. */
    static N buildTree(AccessibilityNodeInfo root, boolean[] truncated, int[] hidden) {
        long deadline = SystemClock.uptimeMillis() + PhoneAccessibilityService.CAPTURE_BUDGET_MS;
        N top = describe(root);
        ArrayDeque<Object[]> queue = new ArrayDeque<>();
        queue.add(new Object[] {top, 0});
        int visited = 1;
        while (!queue.isEmpty()) {
            Object[] item = queue.poll();
            N n = (N) item[0];
            int depth = (Integer) item[1];
            int cc = n.node.getChildCount();
            if (cc == 0) continue;
            if (depth >= MAX_DEPTH) {
                truncated[0] = true;
                continue;
            }
            for (int i = 0; i < cc; i++) {
                if (visited >= PhoneAccessibilityService.MAX_VISIT || SystemClock.uptimeMillis() > deadline) {
                    truncated[0] = true;
                    return top;
                }
                AccessibilityNodeInfo c = n.node.getChild(i);
                if (c == null || !c.isVisibleToUser()) continue;
                visited++;
                if (PhoneAccessibilityService.isProtectedNode(c)) {
                    hidden[0]++;
                    continue;
                }
                N k = describe(c);
                if (k.hidden) hidden[0]++;
                n.kids.add(k);
                queue.add(new Object[] {k, depth + 1});
            }
        }
        return top;
    }

    static boolean collectLabels(N n, List<N> out, int max) {
        for (N k : n.kids) {
            if (k.interactive()) continue; // keeps its own line
            if (!k.text.isEmpty() || !k.desc.isEmpty()) {
                out.add(k);
                if (out.size() > max) return false;
            }
            if (!collectLabels(k, out, max)) return false;
        }
        return true;
    }

    /**
     * Folds the labels under a clickable row into that row, so "Wi-Fi" and its
     * summary do not show up as extra lines an agent might try to click.
     */
    static void mergeLabels(N n) {
        if (n.clickable && !n.scrollable && !n.editable && !n.kids.isEmpty()) {
            List<N> labels = new ArrayList<>();
            // A clickable container with many labels is a screen, not a row.
            if (collectLabels(n, labels, 6) && !labels.isEmpty()) {
                List<String> pieces = new ArrayList<>();
                for (N l : labels) {
                    l.consumed = true;
                    String piece = !l.text.isEmpty() ? l.text : l.desc;
                    if (piece.equalsIgnoreCase(n.text) || piece.equalsIgnoreCase(n.desc)) continue;
                    if (!pieces.contains(piece)) pieces.add(piece);
                }
                if (!pieces.isEmpty()) n.merged = pieces;
            }
        }
        for (N k : n.kids) mergeLabels(k);
    }

    /**
     * Decides which nodes become lines. A clickable wrapper with no label and no
     * id adds nothing once something inside it is listed; web content (Gecko
     * marks every element clickable) is mostly such wrappers.
     *
     * @return whether n or anything below it is kept
     */
    static boolean selectLines(N n, boolean onlyInteractive) {
        boolean below = false;
        for (N k : n.kids) below |= selectLines(k, onlyInteractive);
        // A few pixels peeking out from under a bar are not a usable target.
        boolean self = !n.consumed && n.b.width() >= 6 && n.b.height() >= 6
                && (!onlyInteractive || n.interactive() || n.labeled());
        if (self && onlyInteractive && below && !n.labeled() && n.resId.isEmpty()
                && !n.editable && !n.scrollable && !n.checkable && !n.focused) {
            self = false;
        }
        n.keep = self;
        return self || below;
    }

    static void flatten(N n, List<N> out) {
        n.order = out.size();
        out.add(n);
        for (N k : n.kids) flatten(k, out);
    }

    /** The nodes of root's window that become lines of the tree, in the order they are on screen. */
    static List<N> lines(AccessibilityNodeInfo root, boolean onlyInteractive, boolean[] truncated, int[] hidden) {
        N top = buildTree(root, truncated, hidden);
        mergeLabels(top);
        selectLines(top, onlyInteractive);
        List<N> flat = new ArrayList<>();
        flatten(top, flat);

        List<N> kept = new ArrayList<>();
        for (N n : flat) {
            if (n.keep) kept.add(n);
        }
        return kept;
    }

    static int tier(N n, int screenH) {
        if (n.editable || n.focused) return 0;
        boolean actionable = n.clickable || n.longClickable || n.checkable;
        if (actionable && n.b.centerY() >= screenH * 3 / 4) return 1; // bottom bars: send, input, nav
        if (actionable || n.scrollable) return 2;
        return 3;
    }

    /**
     * Cuts the lines down to limit. Text-only nodes go first, so a long chat
     * cannot push the message box and send button out of the tree; what is
     * left keeps its order on screen.
     */
    static List<N> trim(List<N> kept, int limit, final int screenH) {
        List<N> ranked = new ArrayList<>(kept);
        Collections.sort(ranked, (a, b) -> {
            int ta = tier(a, screenH);
            int tb = tier(b, screenH);
            return ta != tb ? Integer.compare(ta, tb) : Integer.compare(a.order, b.order);
        });
        Set<N> chosen = new HashSet<>(ranked.subList(0, limit));
        List<N> trimmed = new ArrayList<>(limit);
        for (N n : kept) if (chosen.contains(n)) trimmed.add(n);
        return trimmed;
    }

    // ---------------------------------------------------------------- how a line is written

    static String oneLine(String s, int max) {
        return clip(s, max).replace("\n", "\\n").replace("\r", "");
    }

    static String label(N n) {
        if (n.merged == null) return n.text;
        StringBuilder sb = new StringBuilder(n.text);
        for (String piece : n.merged) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(piece);
        }
        return sb.toString();
    }

    /** [node_id] Class "text" desc="…" hint="…" #res_id flags [l,t,r,b] */
    static void appendLine(StringBuilder sb, int id, N n) {
        sb.append('[').append(id).append("] ").append(n.cls);
        String label = label(n);
        if (!label.isEmpty()) sb.append(" \"").append(oneLine(label, 200)).append('"');
        if (!n.desc.isEmpty() && !n.desc.equals(n.text)) {
            sb.append(" desc=\"").append(oneLine(n.desc, 120)).append('"');
        }
        if (!n.hint.isEmpty()) sb.append(" hint=\"").append(oneLine(n.hint, 80)).append('"');
        if (!n.resId.isEmpty()) sb.append(" #").append(n.resId);
        if (n.clickable) sb.append(" click");
        if (n.longClickable) sb.append(" long");
        if (n.editable) sb.append(" edit");
        if (n.scrollable) sb.append(" scroll");
        if (n.checkable) sb.append(n.checked ? " checked" : " unchecked");
        if (n.focused) sb.append(" focus");
        if (n.selected) sb.append(" selected");
        if (!n.enabled) sb.append(" disabled");
        if (n.password) sb.append(n.hasValue ? " password(filled)" : " password");
        sb.append(" [").append(n.b.left).append(',').append(n.b.top).append(',')
                .append(n.b.right).append(',').append(n.b.bottom).append(']');
    }

    static JSONObject nodeJson(int id, N n) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("cls", n.cls);
        String label = label(n);
        if (!label.isEmpty()) o.put("text", clip(label, 300));
        if (!n.desc.isEmpty()) o.put("desc", clip(n.desc, 300));
        if (!n.hint.isEmpty()) o.put("hint", clip(n.hint, 120));
        if (!n.resId.isEmpty()) o.put("res_id", n.resId);
        if (n.clickable) o.put("clickable", true);
        if (n.longClickable) o.put("long_clickable", true);
        if (n.editable) o.put("editable", true);
        if (n.scrollable) o.put("scrollable", true);
        if (n.checkable) o.put("checked", n.checked);
        if (n.focused) o.put("focused", true);
        if (n.selected) o.put("selected", true);
        if (!n.enabled) o.put("enabled", false);
        if (n.password) o.put("password", true);
        o.put("bounds", boundsJson(n.b));
        return o;
    }
}
