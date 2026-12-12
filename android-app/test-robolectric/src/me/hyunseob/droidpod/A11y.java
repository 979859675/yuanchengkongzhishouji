package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.Robolectric;
import org.robolectric.util.ReflectionHelpers;

/**
 * The accessibility service with a screen a test made up: the windows Android
 * would list and the views in them. The service is created but not connected,
 * so it has no overlay and starts nothing.
 */
final class A11y {
    final PhoneAccessibilityService service =
            Robolectric.buildService(PhoneAccessibilityService.class).create().get();
    private final List<AccessibilityWindowInfo> windows = new ArrayList<>();
    private int nextWindowId = 1;

    /** Puts back what the service keeps in static fields. */
    static void reset() {
        ReflectionHelpers.setStaticField(PhoneAccessibilityService.class, "instance", null);
        ReflectionHelpers.setStaticField(PhoneAccessibilityService.class, "lastPackage", "");
        ReflectionHelpers.setStaticField(PhoneAccessibilityService.class, "guardOn", false);
        ReflectionHelpers.setStaticField(PhoneAccessibilityService.class, "hiddenTexts", Collections.<String>emptySet());
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", Collections.<String>emptySet());
    }

    /** Takes every window off the screen. */
    A11y clear() {
        windows.clear();
        shadowOf(service).setWindows(windows);
        shadowOf(service).setRootInActiveWindow(null);
        return this;
    }

    /** Adds a window below the ones already there. */
    AccessibilityWindowInfo window(int type, String title, Rect bounds, Node root) {
        AccessibilityWindowInfo w = AccessibilityWindowInfo.obtain();
        shadowOf(w).setId(nextWindowId++);
        shadowOf(w).setType(type);
        shadowOf(w).setTitle(title);
        shadowOf(w).setBoundsInScreen(bounds);
        if (root != null) {
            shadowOf(w).setRoot(root.info);
            root.into(w);
        }
        windows.add(w);
        shadowOf(service).setWindows(windows);
        return w;
    }

    /** An app window that fills the screen, active and focused, whose root Android hands out as the active one. */
    AccessibilityWindowInfo app(String title, Node root) {
        AccessibilityWindowInfo w = window(AccessibilityWindowInfo.TYPE_APPLICATION, title, new Rect(0, 0, 320, 470), root);
        shadowOf(w).setActive(true);
        shadowOf(w).setFocused(true);
        shadowOf(service).setRootInActiveWindow(root.info);
        return w;
    }

    /** What a client gets for the screen, as text: the fields on one line, then the tree or the nodes. */
    String capture(String paramsJson) throws Exception {
        return show(service.captureScreen(new JSONObject(paramsJson)), true);
    }

    /** The same without the lines of the tree, for screens too long to read. */
    String captureSummary(String paramsJson) throws Exception {
        return show(service.captureScreen(new JSONObject(paramsJson)), false);
    }

    static String show(JSONObject screen, boolean withLines) throws Exception {
        JSONObject head = new JSONObject(screen.toString());
        Object tree = head.remove("tree");
        Object nodes = head.remove("nodes");
        StringBuilder sb = new StringBuilder("  ").append(head).append('\n');
        if (tree != null) {
            String[] lines = tree.toString().isEmpty() ? new String[0] : tree.toString().split("\n", -1);
            if (!withLines) {
                sb.append("    (").append(lines.length).append(" lines)\n");
            } else {
                for (String line : lines) sb.append("    ").append(line).append('\n');
                if (lines.length == 0) sb.append("    (no lines)\n");
            }
        }
        if (nodes != null) {
            JSONArray arr = (JSONArray) nodes;
            if (!withLines) {
                sb.append("    (").append(arr.length()).append(" nodes)\n");
            } else {
                for (int i = 0; i < arr.length(); i++) sb.append("    ").append(arr.get(i)).append('\n');
                if (arr.length() == 0) sb.append("    (no nodes)\n");
            }
        }
        return sb.toString();
    }
}
