package me.hyunseob.droidpod;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import java.io.ByteArrayOutputStream;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public class PhoneAccessibilityService extends AccessibilityService {
    public static volatile PhoneAccessibilityService instance;
    /** Package of the last window-state event. Only a fallback; see {@link #foregroundPackage}. */
    public static volatile String lastPackage = "";

    private static final int SETTLE_QUIET_MS = 280;
    private static final int SETTLE_MAX_MS = 1400;
    private static final int LAYOUT_SAMPLE_NODES = 80;
    private static final int FINISH_TOTAL_BUDGET_MS = 2200;
    /** A performAction() that fails only after this long may still have been delivered. */
    private static final int SLOW_ACTION_MS = 2000;
    private static final int MAX_VISIT = 2000;
    private static final long CAPTURE_BUDGET_MS = 2500;
    private static final int MAX_DEPTH = 60;
    /** Loops (wait, scroll-until) stop this long before the RPC deadline so a tree still fits. */
    private static final long TREE_RESERVE_MS = 1500;
    private static final long SCROLL_LOOP_BUDGET_MS = 12000;
    private static final long WAIT_MAX_MS = 10000;

    private static final int IDS_PER_GEN = 1000;
    private static final int GEN_MOD = 100000;
    private static final int GEN_BLOCK = 500;
    private static final String KEY_GEN_BASE = "tree_gen_base";

    private static final int UI_EVENT_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED
            | AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_SELECTED;

    private volatile long lastUiEventAt;
    private volatile String lastAppPackage = "";
    private volatile AgentOverlay overlay;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        overlay = new AgentOverlay(this);
        // Loads the pairing code so it is redacted from the first tree on.
        BridgeService.getPairingCode(this);
        // The system rebinds this service after boot, app updates and process
        // death, which makes it the most dependable place to bring the bridge back.
        if (!BridgeState.get().serviceRunning) {
            BridgeService.ensureStarted(this);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if ((type & UI_EVENT_MASK) != 0) lastUiEventAt = SystemClock.uptimeMillis();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.getPackageName() != null) {
            lastPackage = event.getPackageName().toString();
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (overlay != null) {
            overlay.destroy();
            overlay = null;
        }
        if (instance == this) instance = null;
    }

    // ---------------------------------------------------------------- overlay

    public void overlayActionStart(String callerName, String action) {
        AgentOverlay ov = overlay;
        if (ov != null && BridgeService.showOverlayEnabled(this)) {
            ov.onActionStart(callerName, action);
        }
    }

    public void overlayActionEnd(long leaseTtlMs) {
        AgentOverlay ov = overlay;
        if (ov != null) {
            ov.onActionEnd(leaseTtlMs);
        }
    }

    public void hideOverlay() {
        AgentOverlay ov = overlay;
        if (ov != null) ov.hideNow();
    }

    public static void hideOverlayNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.hideOverlay();
    }

    /**
     * Glides the agent cursor to a point and waits for it to arrive, so the
     * input that follows lands as the pointer does. Adds at most
     * AgentOverlay.GLIDE_CAP_MS and nothing at all while the control indicator
     * is off or not showing. Called on the RPC thread with inputLock held; the
     * wait is a bounded sleep that takes no other lock.
     *
     * The screen had time to change during the wait, so the checks that
     * allowed this input are run again before it goes out.
     */
    private void aimCursor(int x, int y) throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov == null || !BridgeService.showOverlayEnabled(this)) return;
        if (ov.glideTo(x, y) > 0) recheckAfterGlide();
    }

    /** aimCursor for a whole node: its centre, or wherever in it the cursor already rests. */
    private void aimCursorAt(AccessibilityNodeInfo node, boolean keepIfInside) throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !BridgeService.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        long waited = keepIfInside ? ov.glideInto(r) : ov.glideTo(r.centerX(), r.centerY());
        if (waited > 0) recheckAfterGlide();
    }

    private void recheckAfterGlide() throws BridgeException {
        if (BridgeService.isPaused(this)) {
            throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        }
        guardScreen(true);
    }

    /** The part of a node that is on screen, or null when there is too little to point at. */
    private Rect visibleBounds(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int[] size = screenSize();
        if (!r.intersect(0, 0, size[0], size[1]) || r.width() < 4 || r.height() < 4) return null;
        return r;
    }

    /** The cursor presses at a point for as long as the real contact lasts. */
    private void cursorPress(int x, int y, long holdMs) {
        AgentOverlay ov = overlay;
        if (ov != null && BridgeService.showOverlayEnabled(this)) ov.press(x, y, holdMs);
    }

    /** A click or long click delivered as a node action: press at the node's centre. */
    private void cursorPressNode(AccessibilityNodeInfo node, boolean longClick) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !BridgeService.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r != null) ov.press(r.centerX(), r.centerY(), longClick ? AgentOverlay.NODE_LONG_HOLD_MS : TAP_MS);
    }

    private void cursorDrag(int x1, int y1, int x2, int y2, long durationMs) {
        AgentOverlay ov = overlay;
        if (ov != null && BridgeService.showOverlayEnabled(this)) ov.drag(x1, y1, x2, y2, durationMs);
    }

    /** A scroll delivered as a node action has no finger path; the cursor nudges the way it went. */
    private void cursorNudgeNode(AccessibilityNodeInfo node, String dir) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !BridgeService.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        int dx = "left".equals(dir) ? -1 : "right".equals(dir) ? 1 : 0;
        int dy = "up".equals(dir) ? -1 : "down".equals(dir) ? 1 : 0;
        ov.nudge(r.centerX(), r.centerY(), dx, dy);
    }

    // ---------------------------------------------------------------- small helpers

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private static Integer optInt(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        try {
            return p.getInt(key);
        } catch (Exception e) {
            return null;
        }
    }

    private static String optStr(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        String s = p.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String shortClass(CharSequence cls) {
        String c = cls == null ? "" : cls.toString();
        int dot = c.lastIndexOf('.');
        if (dot >= 0) c = c.substring(dot + 1);
        return c.isEmpty() ? "View" : c;
    }

    private static String shortResId(String resId) {
        if (resId == null) return "";
        int slash = resId.indexOf('/');
        return slash >= 0 ? resId.substring(slash + 1) : resId;
    }

    private static JSONArray boundsJson(Rect r) {
        JSONArray a = new JSONArray();
        a.put(r.left);
        a.put(r.top);
        a.put(r.right);
        a.put(r.bottom);
        return a;
    }

    private void refreshCache() {
        // Without this the client-side node cache can still answer with the
        // pre-action state right after an input.
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                clearCache();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Waits for a quiet stretch of accessibility events after an input, bounded by maxMs. */
    private void settle(long actionAt, int quietMs, int maxMs) {
        long end = actionAt + maxMs;
        while (true) {
            long t = now();
            long last = Math.max(lastUiEventAt, actionAt);
            if (t - last >= quietMs || t >= end) return;
            sleep(Math.min(50, quietMs - (t - last)));
        }
    }

    /**
     * Window ids and bounds, or null while an active/focused window is still
     * sliding onto the screen: mid-transition it reports bounds partly off
     * screen, and every node under it inherits the offset.
     */
    private String windowsSignature() {
        int[] size = screenSize();
        StringBuilder sb = new StringBuilder();
        Rect b = new Rect();
        for (AccessibilityWindowInfo w : windowsSafe()) {
            w.getBoundsInScreen(b);
            if ((w.isActive() || w.isFocused())
                    && (b.left < 0 || b.top < 0 || b.right > size[0] || b.bottom > size[1])) {
                return null;
            }
            sb.append(w.getId()).append(':').append(b.flattenToString()).append(';');
        }
        return sb.toString();
    }

    /**
     * Window bounds plus a BFS sample of visible node bounds in the active
     * window. Bottom sheets and modal dialogs often keep a full-screen Window
     * while animating an inner container's translationY; sampling the active
     * tree detects those slides even when no accessibility events fire during
     * the property animation.
     */
    private String layoutSignature() {
        String winSig = windowsSignature();
        if (winSig == null) return null;
        StringBuilder sb = new StringBuilder(winSig);
        AccessibilityNodeInfo root = getActiveRoot();
        if (root != null) {
            Rect b = new Rect();
            int hash = 17;
            int visited = 0;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            while (!q.isEmpty() && visited < LAYOUT_SAMPLE_NODES) {
                AccessibilityNodeInfo n = q.poll();
                visited++;
                n.getBoundsInScreen(b);
                hash = 31 * hash + b.left;
                hash = 31 * hash + b.top;
                hash = 31 * hash + b.right;
                hash = 31 * hash + b.bottom;
                int cc = n.getChildCount();
                hash = 31 * hash + cc;
                for (int i = 0; i < cc && visited + q.size() < LAYOUT_SAMPLE_NODES; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null && c.isVisibleToUser()) q.add(c);
                }
            }
            sb.append("r:").append(root.getWindowId()).append(':').append(visited).append(':').append(hash);
        }
        sb.append(":e").append(lastUiEventAt);
        return sb.toString();
    }

    /** Waits until two consecutive looks at windows and active layout agree, i.e. transitions have finished. */
    private void waitLayoutStable(long maxMs) {
        long end = now() + maxMs;
        String prev = null;
        while (true) {
            refreshCache();
            String sig = layoutSignature();
            if (sig != null && sig.equals(prev)) return;
            if (now() >= end) return;
            prev = sig;
            sleep(100);
        }
    }

    public boolean isScreenOn() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    public boolean isLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private int[] screenSize() {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmgr == null ? null : dmgr.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                d.getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return new int[] {dm.widthPixels, dm.heightPixels};
            }
        } catch (Exception ignored) {
        }
        dm = getResources().getDisplayMetrics();
        return new int[] {dm.widthPixels, dm.heightPixels};
    }

    /**
     * Rejects UI input that cannot land: screen off, or the keyguard is up.
     * A keyguard with no credential can still be swiped away, so coordinate
     * swipes pass allowInsecureKeyguard.
     */
    private void guardInput(boolean allowInsecureKeyguard) throws BridgeException {
        if (!isScreenOn()) {
            throw BridgeException.notSent("screen_off", "The screen is off.");
        }
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            if (allowInsecureKeyguard && !km.isDeviceSecure()) return;
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    // ---------------------------------------------------------------- windows

    private static boolean isOwnOverlay(AccessibilityWindowInfo w) {
        if (w.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false;
        if (AgentOverlay.WINDOW_TITLE.equals(str(w.getTitle()))) return true;
        return BridgeService.PACKAGE.equals(windowPackage(w));
    }

    private List<AccessibilityWindowInfo> windowsSafe() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws == null || ws.isEmpty()) return Collections.emptyList();
            List<AccessibilityWindowInfo> filtered = new ArrayList<>(ws.size());
            for (AccessibilityWindowInfo w : ws) {
                if (!isOwnOverlay(w)) filtered.add(w);
            }
            return filtered;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private AccessibilityNodeInfo getActiveRoot() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) return root;
        List<AccessibilityWindowInfo> windows = windowsSafe();
        // 1. Focused window (covers dialogs/popups)
        for (AccessibilityWindowInfo w : windows) {
            if (w.isFocused()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 2. Application windows
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 3. System / overlay windows fallback
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM
                    || w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String windowPackage(AccessibilityWindowInfo w) {
        try {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null) return r.getPackageName().toString();
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * The app the user is in: the active (else focused, else topmost) application
     * window. Raw event packages are useless for this, because system UI and the
     * keyboard emit events all the time.
     */
    private String foregroundPackage(List<AccessibilityWindowInfo> ws) {
        for (int pass = 0; pass < 3; pass++) {
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (pass == 0 && !w.isActive()) continue;
                if (pass == 1 && !w.isFocused()) continue;
                String pkg = windowPackage(w);
                if (pkg != null) {
                    lastAppPackage = pkg;
                    return pkg;
                }
            }
        }
        // The notification shade and the keyguard hide every app window; the
        // app underneath is still the one in the foreground.
        return !lastAppPackage.isEmpty() ? lastAppPackage : lastPackage;
    }

    public String foregroundPackage() {
        return foregroundPackage(windowsSafe());
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "app";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "ime";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "divider";
            default:
                return "other";
        }
    }

    /** @param guard leave out the title of a protected app's window, which the app chooses freely */
    private static JSONObject windowJson(AccessibilityWindowInfo w, boolean guard) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", windowTypeName(w.getType()));
        String pkg = windowPackage(w);
        if (pkg != null) o.put("package", pkg);
        String title = str(w.getTitle());
        if (!title.isEmpty() && !(guard && SensitiveApps.isSensitive(pkg))) o.put("title", clip(title, 60));
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        o.put("bounds", boundsJson(b));
        if (w.isActive()) o.put("active", true);
        return o;
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max) {
        boolean guard = BridgeService.sensitiveGuardEnabled(this);
        JSONArray arr = new JSONArray();
        for (AccessibilityWindowInfo w : ws) {
            if (arr.length() >= max) break;
            try {
                arr.put(windowJson(w, guard));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static Rect imeBounds(List<AccessibilityWindowInfo> ws) {
        for (AccessibilityWindowInfo w : ws) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                Rect b = new Rect();
                w.getBoundsInScreen(b);
                if (!b.isEmpty()) return b;
            }
        }
        return null;
    }

    private static boolean windowContains(AccessibilityWindowInfo w, int x, int y) {
        if (Build.VERSION.SDK_INT >= 33) {
            Region region = new Region();
            w.getRegionInScreen(region);
            return region.contains(x, y);
        }
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        return b.contains(x, y);
    }

    /**
     * Refuses a gesture whose point is covered by a window the caller did not
     * mean to touch: a heads-up notification, an overlay, the status or
     * navigation bar, and (unless the caller gave explicit coordinates) the
     * keyboard or another app window.
     *
     * @param nodeWindowId window the target node lives in, or -1 for raw coordinates
     * @param allowIme whether touching the keyboard is acceptable
     */
    private void rejectIfCovered(int x, int y, int nodeWindowId, boolean allowIme) throws BridgeException {
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : windowsSafe()) { // topmost first
            if (windowContains(w, x, y)) {
                top = w;
                break;
            }
        }
        if (top == null || top.isActive()) return;
        int type = top.getType();
        if (nodeWindowId >= 0) {
            if (top.getId() == nodeWindowId) return;
        } else {
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) return;
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && allowIme) return;
        }
        BridgeException e = BridgeException.notSent("obscured",
                "Point (" + x + "," + y + ") is covered by a " + windowTypeName(type) + " window.");
        try {
            e.put("covered_by", windowJson(top, BridgeService.sensitiveGuardEnabled(this)));
        } catch (Exception ignored) {
        }
        throw e.withScreen();
    }

    // ---------------------------------------------------------------- protected screens

    /**
     * The app covered by Sensitive App Guard that is on screen, or null. A
     * protected app in any window counts, not only the foreground one: a
     * screenshot or a coordinate tap reaches split-screen and floating
     * windows just the same. Always null while the guard is switched off.
     */
    public String sensitiveOnScreen() {
        return sensitiveOnScreen(windowsSafe());
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws) {
        boolean on = BridgeService.sensitiveGuardEnabled(this);
        // Every path that reads the screen comes through here first, so this
        // is where the per-node checks below learn the current setting.
        guardOn = on;
        hiddenTexts = on ? NotificationBridgeService.protectedTexts() : Collections.<String>emptySet();
        if (!on) return null;
        String fg = foregroundPackage(ws);
        if (SensitiveApps.isSensitive(fg)) return fg;
        for (AccessibilityWindowInfo w : ws) {
            String pkg = windowPackage(w);
            if (SensitiveApps.isSensitive(pkg)) return pkg;
        }
        return null;
    }

    /**
     * Refuses to read or touch the screen while a protected app is on it.
     *
     * @param alsoOwnUi also refuse while DroidPod's own screen is showing. That
     *     screen holds the pairing code and the switches for these very
     *     protections, so a client may read its (redacted) tree but never
     *     capture its pixels or operate it.
     */
    public void guardScreen(boolean alsoOwnUi) throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        String blocked = sensitiveOnScreen(ws);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!alsoOwnUi) return;
        for (AccessibilityWindowInfo w : ws) {
            if (BridgeService.PACKAGE.equals(windowPackage(w))) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod's own screen cannot be operated or captured remotely.");
            }
        }
    }

    /** Text read from DroidPod's own windows, with the pairing code and the webhook settings blanked out. */
    private static String ownSafe(AccessibilityNodeInfo n, String s) {
        if (s.isEmpty()) return s;
        CharSequence pkg = n.getPackageName();
        if (pkg == null || !BridgeService.PACKAGE.contentEquals(pkg)) return s;
        return BridgeService.redactOwnSecrets(s);
    }

    // A protected app's content also turns up outside its own windows, where
    // the window check above cannot see it: the system UI draws its
    // notifications (shade, lock screen, heads-up banner), a window of another
    // app can embed one of its views, and the recents screen shows a picture
    // of it. The three checks below cover those.

    private static final String SYSTEM_UI = "com.android.systemui";

    /** Sensitive App Guard as of the last {@link #sensitiveOnScreen}. */
    private static volatile boolean guardOn;
    /** What protected apps' notifications say, as of the last {@link #sensitiveOnScreen}; empty while the guard is off. */
    private static volatile Set<String> hiddenTexts = Collections.emptySet();

    /** A node a protected app put into somebody else's window. It is left out of every tree and search. */
    private static boolean isProtectedNode(AccessibilityNodeInfo n) {
        if (!guardOn) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SensitiveApps.isSensitive(pkg.toString());
    }

    /** Whether s, shown by the system UI, is text of a protected app's notification. */
    private static boolean isProtectedText(AccessibilityNodeInfo n, String s) {
        Set<String> hidden = hiddenTexts;
        if (hidden.isEmpty() || s.isEmpty()) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SYSTEM_UI.contentEquals(pkg) && GuardText.matches(s, hidden);
    }

    private static final long APP_NAMES_TTL_MS = 60_000;
    private volatile Map<String, String> protectedAppNames = Collections.emptyMap();
    private volatile long protectedAppNamesAt;

    /** Normalized display name -> package, for the installed apps the guard covers. */
    private Map<String, String> protectedAppNames() {
        long t = now();
        if (protectedAppNamesAt != 0 && t - protectedAppNamesAt < APP_NAMES_TTL_MS) return protectedAppNames;
        Map<String, String> names = new HashMap<>();
        try {
            PackageManager pm = getPackageManager();
            for (ApplicationInfo app : pm.getInstalledApplications(0)) {
                if (!SensitiveApps.isSensitive(app.packageName)) continue;
                putName(names, app.loadLabel(pm), app.packageName);
                // A task is named after its activity, which may carry a label of its own.
                Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(app.packageName);
                for (ResolveInfo ri : pm.queryIntentActivities(launch, 0)) {
                    putName(names, ri.loadLabel(pm), app.packageName);
                }
            }
        } catch (Exception ignored) {
            // Without the list of apps there are no names to look for.
        }
        protectedAppNames = names;
        protectedAppNamesAt = t;
        return names;
    }

    private static void putName(Map<String, String> names, CharSequence label, String pkg) {
        String name = GuardText.normalize(label);
        if (name.length() >= 2) names.put(name, pkg);
    }

    /**
     * Refuses a screenshot that would show a protected app from outside its
     * own windows. The tree leaves such content out node by node; pixels
     * cannot be cut out of a picture as reliably, so the picture is not taken.
     */
    public void guardPixels() throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        String blocked = sensitiveOnScreen(ws);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!guardOn) return;
        final long screenArea = (long) screenSize()[0] * screenSize()[1];
        final Map<String, String> names = protectedAppNames();
        final boolean texts = !hiddenTexts.isEmpty();
        if (!texts && names.isEmpty()) return;
        final Rect r = new Rect();
        for (AccessibilityWindowInfo w : ws) {
            final boolean systemUi = SYSTEM_UI.equals(windowPackage(w));
            final boolean app = w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
            if (!(systemUi && texts) && !(app && !names.isEmpty())) continue;
            AccessibilityNodeInfo root;
            try {
                root = w.getRoot();
            } catch (Exception e) {
                continue;
            }
            final String[] found = new String[2];
            walk(root, n -> {
                String text = isPasswordNode(n) ? "" : str(n.getText());
                String desc = str(n.getContentDescription());
                if (systemUi && (isProtectedText(n, text) || isProtectedText(n, desc))) {
                    found[0] = "blocked_notification";
                    return false;
                }
                if (app) {
                    // A big element named after a protected app is a picture of
                    // it: its card on the recents screen, or one of its widgets.
                    String pkg = names.get(GuardText.normalize(desc));
                    if (pkg == null) pkg = names.get(GuardText.normalize(text));
                    if (pkg != null) {
                        n.getBoundsInScreen(r);
                        if (GuardText.isPreviewSized((long) r.width() * r.height(), screenArea)) {
                            found[0] = "blocked_app";
                            found[1] = pkg;
                            return false;
                        }
                    }
                }
                return true;
            });
            if ("blocked_notification".equals(found[0])) {
                throw BridgeException.guarded("blocked_notification",
                        "A notification from an app protected by Sensitive App Guard is on screen,"
                                + " so the screen is not captured.");
            }
            if (found[0] != null) throw BridgeException.blockedApp(found[1]);
        }
    }

    /** What the user is looking at, reduced to what tells two screens apart. */
    public static final class Snapshot {
        String fgPkg;
        int windowId = -1;
        String title = "";
        String rootPkg = "";

        boolean sameWindow(Snapshot o) {
            return windowId == o.windowId && eq(title, o.title) && eq(rootPkg, o.rootPkg);
        }
    }

    public Snapshot snapshot() {
        return snapshot(windowsSafe(), getActiveRoot());
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root) {
        Snapshot s = new Snapshot();
        s.fgPkg = foregroundPackage(ws);
        if (root != null) {
            s.windowId = root.getWindowId();
            s.rootPkg = str(root.getPackageName());
        }
        for (AccessibilityWindowInfo w : ws) {
            if (w.getId() == s.windowId) {
                s.title = str(w.getTitle());
                break;
            }
        }
        return s;
    }

    public void fillStatus(JSONObject out) throws Exception {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        out.put("foreground_package", foregroundPackage(ws));
        out.put("ime_visible", imeBounds(ws) != null);
        int[] size = screenSize();
        out.put("screen_size", new JSONArray().put(size[0]).put(size[1]));
        out.put("windows", windowsJson(ws, 5));
        // What the system actually granted this service, as opposed to what the XML asks for.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            if (Build.VERSION.SDK_INT >= 31) out.put("accessibility_tool", info.isAccessibilityTool());
            if (Build.VERSION.SDK_INT >= 33) {
                out.put("ime_editor", (info.flags & AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) != 0
                        && getInputMethod() != null);
            }
        }
    }

    /** Polls until pkg is the foreground app. */
    public boolean waitForForeground(String pkg, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (pkg.equals(foregroundPackage())) return true;
            if (now() >= end) return false;
            sleep(120);
        }
    }

    /** Polls until the active window or foreground app differs from before. */
    public boolean waitForChange(Snapshot before, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            Snapshot s = snapshot();
            if (!s.sameWindow(before) || !eq(s.fgPkg, before.fgPkg)) return true;
            if (now() >= end) return false;
            sleep(120);
        }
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
    private static boolean showsHint(AccessibilityNodeInfo n, String raw) {
        if (n.isShowingHintText()) return true;
        if (!n.isEditable() || raw.isEmpty()) return false;
        return raw.equals(str(n.getHintText()));
    }

    /** The text a node really holds: empty while it shows its hint. Do not use on password nodes. */
    private static String realText(AccessibilityNodeInfo n) {
        CharSequence cs = n.getText();
        String raw = cs == null ? "" : cs.toString();
        return showsHint(n, raw.trim()) ? "" : raw;
    }

    /** One accessibility node, described once so the tree, selectors and fingerprints agree. */
    private static final class N {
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

    private static N describe(AccessibilityNodeInfo node) {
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
        if (isProtectedText(node, raw) || isProtectedText(node, desc) || isProtectedText(node, n.hint)) {
            // One field gives the row away as a protected app's: none of it is read.
            n.hidden = true;
            n.hint = "";
            return n;
        }
        n.text = ownSafe(node, raw);
        n.hint = ownSafe(node, n.hint);
        n.desc = ownSafe(node, desc);
        return n;
    }

    /** Breadth-first, so a visit cap thins every subtree instead of dropping the last ones. */
    private N buildTree(AccessibilityNodeInfo root, boolean[] truncated, int[] hidden) {
        long deadline = now() + CAPTURE_BUDGET_MS;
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
                if (visited >= MAX_VISIT || now() > deadline) {
                    truncated[0] = true;
                    return top;
                }
                AccessibilityNodeInfo c = n.node.getChild(i);
                if (c == null || !c.isVisibleToUser()) continue;
                visited++;
                if (isProtectedNode(c)) {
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

    private static boolean collectLabels(N n, List<N> out, int max) {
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
    private static void mergeLabels(N n) {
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
    private static boolean selectLines(N n, boolean onlyInteractive) {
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

    private static void flatten(N n, List<N> out) {
        n.order = out.size();
        out.add(n);
        for (N k : n.kids) flatten(k, out);
    }

    // ---------------------------------------------------------------- generations

    private static final class Entry {
        AccessibilityNodeInfo node;
        String cls;
        String resId;
        String text;
        String desc;
        boolean volatileText;
    }

    /**
     * One captured tree. node_id = gen * 1000 + index, so an id from an older
     * tree can never resolve against a newer one.
     */
    private static final class Generation {
        final int gen;
        final int windowId;
        final List<Entry> entries = new ArrayList<>();
        final Map<AccessibilityNodeInfo, Integer> index = new HashMap<>();

        Generation(int gen, int windowId) {
            this.gen = gen;
            this.windowId = windowId;
        }

        synchronized int idFor(N n) {
            Integer known = index.get(n.node);
            if (known != null) return known;
            if (entries.size() >= IDS_PER_GEN - 1) return -1;
            Entry e = new Entry();
            e.node = n.node;
            e.cls = n.cls;
            e.resId = n.resId;
            e.text = n.text;
            e.desc = n.desc;
            // Field contents change as the agent types; that is not a recycled view.
            e.volatileText = n.editable || n.password;
            entries.add(e);
            int id = gen * IDS_PER_GEN + entries.size();
            index.put(n.node, id);
            return id;
        }

        synchronized Entry get(int id) {
            if (id / IDS_PER_GEN != gen) return null;
            int idx = id % IDS_PER_GEN;
            return idx >= 1 && idx <= entries.size() ? entries.get(idx - 1) : null;
        }
    }

    private volatile Generation current;
    private final Object genLock = new Object();
    private int genNext = -1;
    private int genLimit = -1;

    /** Generation numbers are reserved in persisted blocks so ids stay unique across restarts. */
    private int nextGen() {
        synchronized (genLock) {
            if (genNext < 0 || genNext >= genLimit) {
                SharedPreferences sp = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);
                int base = sp.getInt(KEY_GEN_BASE, 1);
                if (base < 1 || base >= GEN_MOD) base = 1;
                genNext = base;
                genLimit = base + GEN_BLOCK;
                sp.edit().putInt(KEY_GEN_BASE, genLimit >= GEN_MOD ? 1 : genLimit).apply();
            }
            return genNext++;
        }
    }

    private static BridgeException stale(int nodeId, String why) {
        return BridgeException.notSent("stale_node", "node_id " + nodeId + " is stale: " + why).withScreen();
    }

    /**
     * Turns a node_id back into a live node, or fails with stale_node when the
     * id is from an older tree, the node left the active window, or the view
     * was recycled for other content (RecyclerView / LazyColumn).
     */
    private AccessibilityNodeInfo resolveNode(int nodeId) throws BridgeException {
        Generation g = current;
        Entry e = g == null ? null : g.get(nodeId);
        if (e == null) throw stale(nodeId, "it does not belong to the latest tree");
        AccessibilityNodeInfo n = e.node;
        if (!n.refresh()) throw stale(nodeId, "the node is gone");
        if (!n.isVisibleToUser()) throw stale(nodeId, "the node is no longer visible");
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null || root.getWindowId() != n.getWindowId()) {
            throw stale(nodeId, "its window is no longer the active window");
        }
        N d = describe(n);
        if (!d.cls.equals(e.cls) || !d.resId.equals(e.resId) || !d.desc.equals(e.desc)
                || (!e.volatileText && !d.text.equals(e.text))) {
            throw stale(nodeId, "the view now shows different content");
        }
        return n;
    }

    // ---------------------------------------------------------------- tree capture

    private static final class Capture {
        JSONObject screen;
        Snapshot snap;
    }

    public JSONObject captureScreen(JSONObject p) throws Exception {
        return capture(p).screen;
    }

    private static int tier(N n, int screenH) {
        if (n.editable || n.focused) return 0;
        boolean actionable = n.clickable || n.longClickable || n.checkable;
        if (actionable && n.b.centerY() >= screenH * 3 / 4) return 1; // bottom bars: send, input, nav
        if (actionable || n.scrollable) return 2;
        return 3;
    }

    private Capture capture(JSONObject p) throws Exception {
        boolean compact = !"json".equals(p.optString("format", "compact"));
        boolean onlyInteractive = p.optBoolean("only_interactive", true);
        int limit = Math.max(10, Math.min(p.optInt("max_nodes", 120), 300));

        List<AccessibilityWindowInfo> ws = windowsSafe();
        AccessibilityNodeInfo root = getActiveRoot();
        Capture cap = new Capture();
        cap.snap = snapshot(ws, root);

        JSONObject screen = new JSONObject();
        cap.screen = screen;
        screen.put("format", compact ? "compact" : "json");
        screen.put("package", cap.snap.fgPkg);
        if (root != null && !cap.snap.rootPkg.isEmpty() && !cap.snap.rootPkg.equals(cap.snap.fgPkg)) {
            screen.put("tree_package", cap.snap.rootPkg);
        }
        screen.put("screen_on", isScreenOn());
        screen.put("is_locked", isLocked());
        screen.put("ime_visible", imeBounds(ws) != null);
        screen.put("windows", windowsJson(ws, 5));

        // Every tree a client ever receives is built here, so this one check
        // also covers the screen an allowed input led into (a tap on a
        // launcher icon, a link, the back button).
        String blocked = sensitiveOnScreen(ws);
        if (blocked != null) {
            current = new Generation(nextGen(), -1);
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "blocked_app");
            screen.put("blocked_package", blocked);
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        if (root == null) {
            current = new Generation(nextGen(), -1);
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "no_active_window");
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        boolean[] truncated = {false};
        int[] hidden = {0};
        N top = buildTree(root, truncated, hidden);
        mergeLabels(top);
        selectLines(top, onlyInteractive);
        List<N> flat = new ArrayList<>();
        flatten(top, flat);

        List<N> kept = new ArrayList<>();
        for (N n : flat) {
            if (n.keep) kept.add(n);
        }

        int omitted = 0;
        if (kept.size() > limit) {
            // Over the cap, text-only nodes go first, so a long chat cannot push
            // the message box and send button out of the tree.
            final int screenH = screenSize()[1];
            List<N> ranked = new ArrayList<>(kept);
            Collections.sort(ranked, (a, b) -> {
                int ta = tier(a, screenH);
                int tb = tier(b, screenH);
                return ta != tb ? Integer.compare(ta, tb) : Integer.compare(a.order, b.order);
            });
            Set<N> chosen = new HashSet<>(ranked.subList(0, limit));
            omitted = kept.size() - limit;
            List<N> trimmed = new ArrayList<>(limit);
            for (N n : kept) if (chosen.contains(n)) trimmed.add(n);
            kept = trimmed;
            truncated[0] = true;
        }

        Generation g = new Generation(nextGen(), root.getWindowId());
        StringBuilder lines = new StringBuilder();
        JSONArray nodes = new JSONArray();
        int count = 0;
        for (N n : kept) {
            int id = g.idFor(n);
            if (id < 0) {
                truncated[0] = true;
                break;
            }
            count++;
            if (compact) {
                if (lines.length() > 0) lines.append('\n');
                appendLine(lines, id, n);
            } else {
                nodes.put(nodeJson(id, n));
            }
        }
        current = g;

        screen.put("truncated", truncated[0]);
        screen.put("node_count", count);
        if (omitted > 0) screen.put("omitted", omitted);
        // Says only that something was left out, never what.
        if (hidden[0] > 0) screen.put("hidden_protected", hidden[0]);
        if (compact) screen.put("tree", lines.toString());
        else screen.put("nodes", nodes);
        return cap;
    }

    private static String oneLine(String s, int max) {
        return clip(s, max).replace("\n", "\\n").replace("\r", "");
    }

    private static String label(N n) {
        if (n.merged == null) return n.text;
        StringBuilder sb = new StringBuilder(n.text);
        for (String piece : n.merged) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(piece);
        }
        return sb.toString();
    }

    /** [node_id] Class "text" desc="…" hint="…" #res_id flags [l,t,r,b] */
    private static void appendLine(StringBuilder sb, int id, N n) {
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

    private static JSONObject nodeJson(int id, N n) throws Exception {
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

    /** A selectable target, addressed by an id from the generation attached to the same result. */
    private JSONObject candidateJson(AccessibilityNodeInfo node, String matched) throws Exception {
        N n = describe(node);
        JSONObject o = new JSONObject();
        Generation g = current;
        int id = g == null ? -1 : g.idFor(n);
        if (id > 0) o.put("node_id", id);
        o.put("cls", n.cls);
        String text = !n.text.isEmpty() ? n.text : (matched != null ? matched : "");
        if (!text.isEmpty()) o.put("text", clip(text, 120));
        if (!n.desc.isEmpty()) o.put("desc", clip(n.desc, 120));
        if (!n.hint.isEmpty()) o.put("hint", clip(n.hint, 80));
        if (!n.resId.isEmpty()) o.put("res_id", n.resId);
        if (n.password) o.put("password", true);
        o.put("bounds", boundsJson(n.b));
        return o;
    }

    /** A text match, reported as the row it belongs to so its id is one the tree shows. */
    private JSONObject matchJson(AccessibilityNodeInfo match, String matched) throws Exception {
        AccessibilityNodeInfo row = actionableAncestor(match, false);
        return candidateJson(row != null ? row : match, matched);
    }

    /**
     * For reads that no input preceded: if the screen is in the middle of a
     * transition, let it finish, since a tree taken halfway mixes two screens
     * and reports bounds that are still moving.
     */
    private void steadyScreen() {
        long t = now();
        boolean busy = t - lastUiEventAt < 150;
        if (busy) settle(t, 150, 700);
        String sig = windowsSignature();
        if (busy || sig == null) {
            waitLayoutStable(900);
            refreshCache();
        }
    }

    public JSONObject getTree(JSONObject p) throws Exception {
        steadyScreen();
        return new JSONObject().put("screen", captureScreen(p));
    }

    /**
     * Settles after an input and attaches the resulting screen. window_changed
     * and app_changed are observations of what the input led to, not errors.
     */
    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p) throws Exception {
        if (!p.optBoolean("return_tree", true)) return;
        settle(actionAt, SETTLE_QUIET_MS, SETTLE_MAX_MS);
        long stableBudget = Math.min(1200, Math.max(400, (actionAt + FINISH_TOTAL_BUDGET_MS) - now()));
        waitLayoutStable(stableBudget);
        refreshCache();
        Capture cap = capture(p);
        if (before != null) {
            out.put("window_changed", !before.sameWindow(cap.snap));
            out.put("app_changed", !eq(before.fgPkg, cap.snap.fgPkg));
        }
        out.put("screen", cap.screen);
    }

    /** The screen attached to a failed input, after whatever it set off has settled. */
    public JSONObject captureAfterFailure(JSONObject p) throws Exception {
        settle(now(), 150, 600);
        waitLayoutStable(800);
        refreshCache();
        return captureScreen(p);
    }

    // ---------------------------------------------------------------- traversal & selectors

    private interface Visitor {
        /** @return false to stop the walk */
        boolean visit(AccessibilityNodeInfo n);
    }

    /** Document-order walk over the visible nodes under root. */
    private static void walk(AccessibilityNodeInfo root, Visitor v) {
        if (root == null) return;
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        long deadline = now() + CAPTURE_BUDGET_MS;
        while (!stack.isEmpty() && visited < MAX_VISIT && now() < deadline) {
            AccessibilityNodeInfo n = stack.pop();
            visited++;
            if (!v.visit(n)) return;
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null && c.isVisibleToUser() && !isProtectedNode(c)) stack.push(c);
            }
        }
    }

    /** Text and description a node shows, minus placeholders and passwords. */
    private static String[] shownText(AccessibilityNodeInfo n) {
        String t = isPasswordNode(n) ? "" : realText(n).trim();
        String d = str(n.getContentDescription());
        if (isProtectedText(n, t) || isProtectedText(n, d)) return new String[] {"", ""};
        return new String[] {ownSafe(n, t), ownSafe(n, d)};
    }

    /**
     * The node itself when it is clickable, else the nearest clickable ancestor
     * that is still "the same control": the climb stops at a scrolling container
     * or anything covering most of the screen (a clickable WebView or root), which
     * would turn a click on a label into a click on the page.
     */
    private AccessibilityNodeInfo actionableAncestor(AccessibilityNodeInfo n, boolean longClick) {
        int[] size = screenSize();
        long half = (long) size[0] * size[1] / 2;
        Rect b = new Rect();
        AccessibilityNodeInfo cur = n;
        for (int up = 0; up < 7 && cur != null; up++) {
            if (up > 0) {
                if (cur.isScrollable()) return null;
                cur.getBoundsInScreen(b);
                if ((long) b.width() * b.height() > half) return null;
            }
            if (longClick ? cur.isLongClickable() : cur.isClickable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /**
     * Resolves text / res_id to the single target it names. An exact match wins
     * when it is unique; several distinct clickable targets are never guessed
     * between and come back as ambiguous_selector with candidates.
     */
    private AccessibilityNodeInfo resolveSelector(String text, String resId, boolean longClick, JSONObject p)
            throws Exception {
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null) {
            throw BridgeException.notSent("no_active_window", "No active window to search.").withScreen();
        }
        final String q = text == null ? null : text.trim().toLowerCase(Locale.ROOT);
        final String rid = resId == null ? null : resId.trim();
        // target -> matched label, per match quality
        final Map<AccessibilityNodeInfo, String> exact = new LinkedHashMap<>();
        final Map<AccessibilityNodeInfo, String> partial = new LinkedHashMap<>();
        final Set<AccessibilityNodeInfo> clickableTargets = new HashSet<>();

        walk(root, n -> {
            if (rid != null) {
                String full = n.getViewIdResourceName();
                if (full == null || !(full.equals(rid) || shortResId(full).equals(rid))) return true;
            }
            boolean isExact = true;
            String matched = null;
            if (q != null) {
                String[] td = shownText(n);
                String t = td[0].toLowerCase(Locale.ROOT);
                String d = td[1].toLowerCase(Locale.ROOT);
                if (t.equals(q)) matched = td[0];
                else if (d.equals(q)) matched = td[1];
                else if (t.contains(q)) {
                    matched = td[0];
                    isExact = false;
                } else if (d.contains(q)) {
                    matched = td[1];
                    isExact = false;
                } else return true;
            }
            AccessibilityNodeInfo actionable = actionableAncestor(n, longClick);
            AccessibilityNodeInfo target = actionable != null ? actionable : n;
            if (actionable != null) clickableTargets.add(target);
            Map<AccessibilityNodeInfo, String> bucket = isExact ? exact : partial;
            if (!bucket.containsKey(target)) bucket.put(target, matched);
            return true;
        });

        Map<AccessibilityNodeInfo, String> pool = !exact.isEmpty() ? exact : partial;
        if (pool.isEmpty()) {
            throw BridgeException.notSent("no_match", "No visible node matches "
                    + (text != null ? "text \"" + text + "\"" : "")
                    + (text != null && resId != null ? " and " : "")
                    + (resId != null ? "res_id \"" + resId + "\"" : "") + ".").withScreen();
        }
        // A plain label that merely repeats the text is not a rival to a clickable target.
        List<AccessibilityNodeInfo> targets = new ArrayList<>();
        for (AccessibilityNodeInfo t : pool.keySet()) if (clickableTargets.contains(t)) targets.add(t);
        if (targets.isEmpty()) targets.addAll(pool.keySet());
        if (targets.size() == 1) return targets.get(0);

        JSONObject screen = captureScreen(p);
        JSONArray candidates = new JSONArray();
        for (AccessibilityNodeInfo t : targets) {
            if (candidates.length() >= 8) break;
            candidates.put(candidateJson(t, pool.get(t)));
        }
        throw BridgeException.notSent("ambiguous_selector",
                        targets.size() + " targets match; refusing to guess.")
                .put("candidates", candidates)
                .put("screen", screen);
    }

    // ---------------------------------------------------------------- gestures

    private enum Gesture { COMPLETED, CANCELLED, REJECTED, TIMEOUT }

    private Gesture runGesture(Path path, long durationMs) {
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Gesture> result = new AtomicReference<>(Gesture.TIMEOUT);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                result.set(Gesture.COMPLETED);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                result.set(Gesture.CANCELLED);
                latch.countDown();
            }
        }, null);
        if (!dispatched) return Gesture.REJECTED;
        try {
            latch.await(durationMs + 2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    /** A cancelled or unconfirmed gesture may have touched the screen partway. */
    private static void requireCompleted(Gesture g) throws BridgeException {
        switch (g) {
            case COMPLETED:
                return;
            case REJECTED:
                throw BridgeException.notSent("gesture_rejected", "The system refused to dispatch the gesture.");
            case CANCELLED:
                throw BridgeException.unknown("gesture_cancelled",
                        "The gesture was cancelled partway and may have partly landed.").withScreen();
            default:
                throw BridgeException.unknown("gesture_timeout",
                        "The gesture was dispatched but never confirmed.").withScreen();
        }
    }

    /** How long a dispatched tap and long press keep the finger down. */
    private static final long TAP_MS = 80;
    private static final long LONG_PRESS_MS = 700;

    private Gesture tap(int x, int y, boolean longPress) {
        Path p = new Path();
        p.moveTo(x, y);
        return runGesture(p, longPress ? LONG_PRESS_MS : TAP_MS);
    }

    private Gesture swipe(int x1, int y1, int x2, int y2, long durationMs) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        return runGesture(p, durationMs);
    }

    // ---------------------------------------------------------------- screenshot

    private volatile int shotScreenW, shotScreenH, shotImageW, shotImageH;

    /** One screenshot is encoded at a time, off the main thread. */
    private static final Executor SHOT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-screenshot");
        t.setDaemon(true);
        return t;
    });

    public JSONObject takeScreenshotBase64(int maxWidth, int quality) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            throw BridgeException.failed("unsupported", "takeScreenshot requires Android 11+ (API 30)");
        }
        int targetMaxW = Math.max(240, Math.min(maxWidth, 1080));
        int jpegQuality = Math.max(30, Math.min(quality, 95));

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<JSONObject> outRef = new AtomicReference<>();
        AtomicReference<String> errRef = new AtomicReference<>();

        AgentOverlay ov = overlay;
        if (ov != null) ov.suppressForScreenshot(true);
        try {
            // Copying, scaling and compressing a full-screen bitmap takes long
            // enough to stall the main thread, which also delivers this
            // service's accessibility events; the callback runs elsewhere.
            takeScreenshot(Display.DEFAULT_DISPLAY, SHOT_EXECUTOR, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    HardwareBuffer hb = screenshot.getHardwareBuffer();
                    try {
                        ColorSpace cs = screenshot.getColorSpace();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                        if (hw == null) {
                            errRef.set("Failed to wrap HardwareBuffer into Bitmap");
                            return;
                        }
                        Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        if (soft == null) {
                            errRef.set("Failed to copy hardware bitmap");
                            return;
                        }
                        int origW = soft.getWidth();
                        int origH = soft.getHeight();
                        Bitmap finalBmp = soft;
                        if (origW > targetMaxW) {
                            int scaledH = Math.max(1, (int) Math.round((double) origH * targetMaxW / origW));
                            finalBmp = Bitmap.createScaledBitmap(soft, targetMaxW, scaledH, true);
                            soft.recycle();
                        }
                        int imgW = finalBmp.getWidth();
                        int imgH = finalBmp.getHeight();
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos);
                        finalBmp.recycle();

                        String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                        JSONObject obj = new JSONObject();
                        obj.put("mime_type", "image/jpeg");
                        obj.put("base64", b64);
                        obj.put("screen_width", origW);
                        obj.put("screen_height", origH);
                        obj.put("image_width", imgW);
                        obj.put("image_height", imgH);
                        shotScreenW = origW;
                        shotScreenH = origH;
                        shotImageW = imgW;
                        shotImageH = imgH;
                        outRef.set(obj);
                    } catch (Exception e) {
                        errRef.set(e.getMessage() != null ? e.getMessage() : e.toString());
                    } finally {
                        hb.close();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    errRef.set("takeScreenshot failed with errorCode=" + errorCode);
                    latch.countDown();
                }
            });

            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw BridgeException.failed("screenshot_timeout", "takeScreenshot timed out");
            }
        } finally {
            if (ov != null) ov.suppressForScreenshot(false);
        }
        if (errRef.get() != null) {
            throw BridgeException.failed("screenshot_failed", errRef.get());
        }
        return outRef.get();
    }

    // ---------------------------------------------------------------- click

    public JSONObject click(JSONObject p) throws Exception {
        boolean longClick = p.optBoolean("long_click", false);
        Integer nodeId = optInt(p, "node_id");
        String text = optStr(p, "text");
        String resId = optStr(p, "res_id");
        Integer x = optInt(p, "x");
        Integer y = optInt(p, "y");
        boolean byNode = nodeId != null || text != null || resId != null;
        if (!byNode && (x == null || y == null)) {
            throw BridgeException.notSent("invalid_args", "Provide node_id, text, res_id, or x and y.");
        }
        guardInput(false);

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();

        if (!byNode) {
            int tx = x;
            int ty = y;
            if ("screenshot".equals(p.optString("coord_space", "screen"))) {
                if (shotImageW <= 0 || shotImageH <= 0) {
                    throw BridgeException.notSent("no_screenshot",
                            "coord_space \"screenshot\" needs a phone_screenshot taken first.");
                }
                tx = (int) Math.round((double) x * shotScreenW / shotImageW);
                ty = (int) Math.round((double) y * shotScreenH / shotImageH);
            }
            int[] size = screenSize();
            if (tx < 0 || ty < 0 || tx >= size[0] || ty >= size[1]) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + tx + "," + ty + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
            aimCursor(tx, ty);
            rejectIfCovered(tx, ty, -1, true);
            cursorPress(tx, ty, longClick ? LONG_PRESS_MS : TAP_MS);
            long at = now();
            requireCompleted(tap(tx, ty, longClick));
            out.put("outcome", BridgeException.SENT);
            out.put("method", "gesture_xy");
            out.put("x", tx);
            out.put("y", ty);
            finishAction(out, before, at, p);
            return out;
        }

        AccessibilityNodeInfo target = nodeId != null
                ? resolveNode(nodeId)
                : resolveSelector(text, resId, longClick, p);
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The target is disabled.").withScreen();
        }

        // Promote to a clickable ancestor only when the target itself is not
        // clickable, and deliver exactly one action.
        // Web DOM nodes (Chrome Custom Tabs, Android WebView, GeckoView) often
        // report ACTION_CLICK=true while only moving focus instead of firing
        // touch/pointer handlers on SPA tabs and custom controls. Deliver a
        // single real touch gesture up front so the click is never sent twice.
        boolean preferGesture = isWebContentNode(target);
        AccessibilityNodeInfo actionable = actionableAncestor(target, longClick);
        // Either way the input lands on the target's centre; bring the cursor there first.
        aimCursorAt(target, false);
        long at = now();
        if (!preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                // A slow refusal is not proof that nothing happened; tapping as
                // well could click twice.
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }

        Rect r = new Rect();
        target.getBoundsInScreen(r);
        int[] size = screenSize();
        boolean onScreen = r.intersect(0, 0, size[0], size[1]) && r.width() >= 4 && r.height() >= 4;
        if (onScreen) {
            int cx = r.centerX();
            int cy = r.centerY();
            rejectIfCovered(cx, cy, target.getWindowId(), false);
            cursorPress(cx, cy, longClick ? LONG_PRESS_MS : TAP_MS);
            at = now();
            requireCompleted(tap(cx, cy, longClick));
            out.put("outcome", BridgeException.SENT);
            out.put("method", preferGesture ? "gesture_web" : "gesture_bounds_fallback");
            out.put("x", cx);
            out.put("y", cy);
            finishAction(out, before, at, p);
            return out;
        }
        if (preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            at = now();
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }
        throw BridgeException.notSent("not_visible", "The target is off screen.").withScreen();
    }

    /**
     * Whether node is a DOM node inside a WebView / Chrome Custom Tab / browser
     * engine (as opposed to the browser's own native toolbar or an Android view).
     */
    private static boolean isWebContentNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Bundle extras = node.getExtras();
            if (extras != null && extras.containsKey("AccessibilityNodeInfo.chromeRole")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 48 && cur != null; up++) {
            CharSequence cls = cur.getClassName();
            if (cls != null) {
                String c = cls.toString();
                if ("android.webkit.WebView".equals(c) || c.endsWith(".WebView") || c.endsWith(".GeckoView")) {
                    return up > 0;
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- type

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFC);
        return n.replace("\r\n", "\n").replace('\u00a0', ' ').trim();
    }

    private static final class ImeState {
        /** True when the editor's own IME options were readable for the target field. */
        boolean known;
        int action;
        boolean noEnter;
        InputMethod.AccessibilityInputConnection connection;
    }

    /** Reads the editor's IME options through the accessibility input method (API 33+). */
    private ImeState imeState(AccessibilityNodeInfo target, long waitMs) {
        ImeState s = new ImeState();
        if (Build.VERSION.SDK_INT < 33) return s;
        long end = now() + waitMs;
        while (true) {
            try {
                InputMethod im = getInputMethod();
                if (im != null && im.getCurrentInputStarted()) {
                    EditorInfo ei = im.getCurrentInputEditorInfo();
                    CharSequence pkg = target.getPackageName();
                    if (ei != null && (ei.packageName == null || pkg == null || ei.packageName.contentEquals(pkg))) {
                        s.known = true;
                        s.action = ei.imeOptions & EditorInfo.IME_MASK_ACTION;
                        s.noEnter = (ei.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
                        s.connection = im.getCurrentInputConnection();
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (now() >= end) return s;
            sleep(50);
        }
    }

    private static String imeActionName(int action) {
        switch (action) {
            case EditorInfo.IME_ACTION_GO:
                return "go";
            case EditorInfo.IME_ACTION_SEARCH:
                return "search";
            case EditorInfo.IME_ACTION_SEND:
                return "send";
            case EditorInfo.IME_ACTION_NEXT:
                return "next";
            case EditorInfo.IME_ACTION_DONE:
                return "done";
            case EditorInfo.IME_ACTION_PREVIOUS:
                return "previous";
            case EditorInfo.IME_ACTION_NONE:
                return "none";
            default:
                return "unspecified";
        }
    }

    private static boolean isRealImeAction(int action) {
        return action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH
                || action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_NEXT
                || action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_PREVIOUS;
    }

    private static boolean hasAction(AccessibilityNodeInfo n, int actionId) {
        for (AccessibilityAction a : n.getActionList()) {
            if (a.getId() == actionId) return true;
        }
        return false;
    }

    /** Fallback for fields that reject ACTION_SET_TEXT: write through the input connection. */
    private boolean commitViaIme(AccessibilityNodeInfo target, String text, boolean append) {
        ImeState ime = imeState(target, 400);
        if (!ime.known || ime.connection == null) return false;
        try {
            SurroundingText st = ime.connection.getSurroundingText(100000, 100000, 0);
            int len = st == null || st.getText() == null ? 0 : st.getOffset() + st.getText().length();
            if (append) ime.connection.setSelection(len, len);
            else ime.connection.setSelection(0, len);
            ime.connection.commitText(text, 1, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private AccessibilityNodeInfo focusedInput() {
        AccessibilityNodeInfo f = null;
        try {
            f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (Exception ignored) {
        }
        if (f == null) {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        return f != null && f.isEditable() && f.isVisibleToUser() ? f : null;
    }

    private static boolean waitFocused(AccessibilityNodeInfo n, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (n.refresh() && n.isFocused()) return true;
            if (now() >= end) return false;
            sleep(40);
        }
    }

    public JSONObject typeText(JSONObject p) throws Exception {
        String text = p.has("text") && !p.isNull("text") ? p.getString("text") : null;
        boolean submit = p.optBoolean("submit", false);
        boolean append = p.optBoolean("append", false);
        Integer nodeId = optInt(p, "node_id");
        if (text == null && !submit) {
            throw BridgeException.notSent("invalid_args", "text is required unless submit is true.");
        }
        guardInput(false);

        AccessibilityNodeInfo target;
        if (nodeId != null) {
            target = resolveNode(nodeId);
            if (!target.isEditable()) {
                throw BridgeException.notSent("not_editable", "node_id " + nodeId + " is not an input field.")
                        .withScreen();
            }
        } else {
            // Typing into whichever field happens to come first would put text
            // in the wrong place without anyone noticing.
            target = focusedInput();
            if (target == null) {
                JSONObject screen = captureScreen(p);
                JSONArray candidates = new JSONArray();
                List<AccessibilityNodeInfo> editables = new ArrayList<>();
                walk(getActiveRoot(), n -> {
                    if (n.isEditable()) editables.add(n);
                    return editables.size() < 8;
                });
                for (AccessibilityNodeInfo e : editables) candidates.put(candidateJson(e, null));
                throw BridgeException.notSent("no_focused_field", "No input field is focused.")
                        .put("candidates", candidates)
                        .put("screen", screen);
            }
        }
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The field is disabled.").withScreen();
        }

        // Typing has no touch point; the cursor only goes to the field it is about to fill.
        aimCursorAt(target, true);

        Snapshot before = snapshot();
        boolean imeBefore = imeBounds(windowsSafe()) != null;
        boolean password = isPasswordNode(target);
        String valueBefore = password ? "" : realText(target);
        JSONObject out = new JSONObject();
        long at = now();

        if (!target.isFocused()) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (!waitFocused(target, 300)) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                waitFocused(target, 400);
            }
        }

        boolean matches = true;
        if (text != null) {
            if (append && password) {
                throw BridgeException.notSent("append_unsupported",
                        "append is not available on password fields, whose content cannot be read.");
            }
            String finalText = append ? valueBefore + text : text;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            at = now();
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            long took = now() - at;
            String method = "set_text";
            if (!ok) {
                if (took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the text; it may still have been set.")
                            .withScreen();
                }
                at = now();
                ok = commitViaIme(target, text, append);
                method = "ime_commit";
            }
            if (!ok) {
                throw BridgeException.notSent("set_text_failed",
                        "The field accepted neither ACTION_SET_TEXT nor an input-connection commit.")
                        .withScreen();
            }
            out.put("method", method);

            // The field updates asynchronously; give it a moment before judging.
            String expected = normalize(finalText);
            String value = null;
            boolean gone = false;
            long end = now() + 500;
            while (true) {
                if (!target.refresh()) {
                    gone = true;
                    break;
                }
                value = realText(target);
                matches = password
                        ? value.codePointCount(0, value.length()) == finalText.codePointCount(0, finalText.length())
                        : normalize(value).equals(expected);
                if (matches || now() >= end) break;
                sleep(50);
            }
            if (gone) {
                matches = false;
                out.put("value_matches", JSONObject.NULL);
                out.put("field_gone", true);
            } else {
                if (password) out.put("value_masked", true);
                else out.put("value", clip(value, 500));
                out.put("value_matches", matches);
            }
            if (!password && !valueBefore.trim().isEmpty()) {
                out.put("value_before", clip(valueBefore, 2000));
            }
            out.put("outcome", BridgeException.SENT);
        }

        if (submit) {
            String reason = null;
            String method = null;
            ImeState ime = null;
            if (text != null && !matches) {
                reason = "value_mismatch";
            } else {
                target.refresh();
                ime = imeState(target, 500);
                boolean imeEnter = Build.VERSION.SDK_INT >= 30
                        && hasAction(target, AccessibilityAction.ACTION_IME_ENTER.getId());
                // A multiline field (a chat box) turns "enter" into a newline;
                // only a real editor action counts as submit.
                boolean real = ime.known
                        ? isRealImeAction(ime.action) && !ime.noEnter
                        : imeEnter && !target.isMultiLine();
                if (!real) reason = "no_ime_action";
                else if (imeEnter) method = "ime_enter";
                else if (ime.known && ime.connection != null) method = "editor_action";
                else reason = "no_ime_action";
            }
            if (ime != null && ime.known) {
                out.put("ime_action", imeActionName(ime.action));
                if (ime.noEnter) out.put("ime_no_enter_action", true);
            }

            if (method == null) {
                out.put("submit_sent", false);
                out.put("submit_reason", reason);
                if (text == null) {
                    throw BridgeException.notSent("no_ime_action",
                            "This field has no IME submit action.").withScreen();
                }
            } else {
                String valueAtSubmit = password ? "" : realText(target);
                at = now();
                boolean ok;
                if ("ime_enter".equals(method)) {
                    ok = target.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
                } else {
                    ime.connection.performEditorAction(ime.action);
                    ok = true;
                }
                long took = now() - at;
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the submit; it may still have run.")
                            .withScreen();
                }
                out.put("submit_sent", ok);
                if (!ok) {
                    out.put("submit_reason", "ime_action_failed");
                    if (text == null) {
                        throw BridgeException.notSent("ime_action_failed",
                                "The field refused its IME action.").withScreen();
                    }
                } else {
                    out.put("submit_method", method);
                    out.put("outcome", BridgeException.SENT);
                    settle(at, SETTLE_QUIET_MS, SETTLE_MAX_MS);
                    refreshCache();
                    Snapshot after = snapshot();
                    String effect;
                    if (!eq(before.fgPkg, after.fgPkg)) effect = "app_changed";
                    else if (!before.sameWindow(after)) effect = "window_changed";
                    else if (!target.refresh() || !target.isVisibleToUser()) effect = "field_gone";
                    else if (!password && !valueAtSubmit.trim().isEmpty() && realText(target).trim().isEmpty()) {
                        effect = "field_cleared";
                    } else if (!target.isFocused()) effect = "focus_moved";
                    else if (imeBefore && imeBounds(windowsSafe()) == null) effect = "ime_hidden";
                    else effect = "none_observed";
                    out.put("submit_effect", effect);
                }
            }
        }

        finishAction(out, before, at, p);
        return out;
    }

    // ---------------------------------------------------------------- scroll

    private static int specificScrollAction(String dir) {
        switch (dir) {
            case "up":
                return android.R.id.accessibilityActionScrollUp;
            case "left":
                return android.R.id.accessibilityActionScrollLeft;
            case "right":
                return android.R.id.accessibilityActionScrollRight;
            default:
                return android.R.id.accessibilityActionScrollDown;
        }
    }

    private static int genericScrollAction(String dir) {
        return ("up".equals(dir) || "left".equals(dir))
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    }

    private static boolean hasAnyScrollAction(AccessibilityNodeInfo n) {
        for (AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            if (id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    || id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    || id == android.R.id.accessibilityActionScrollUp
                    || id == android.R.id.accessibilityActionScrollDown
                    || id == android.R.id.accessibilityActionScrollLeft
                    || id == android.R.id.accessibilityActionScrollRight) {
                return true;
            }
        }
        return false;
    }

    /** TRUE vertical, FALSE horizontal, null when it scrolls both ways. */
    private static Boolean scrollsVertically(AccessibilityNodeInfo n) {
        boolean v = hasAction(n, android.R.id.accessibilityActionScrollDown)
                || hasAction(n, android.R.id.accessibilityActionScrollUp);
        boolean h = hasAction(n, android.R.id.accessibilityActionScrollLeft)
                || hasAction(n, android.R.id.accessibilityActionScrollRight);
        if (v && h) return null;
        if (v) return Boolean.TRUE;
        if (h) return Boolean.FALSE;
        // Lists only offer forward/backward, which a horizontal pager would
        // happily take for "down".
        AccessibilityNodeInfo.CollectionInfo ci = n.getCollectionInfo();
        if (ci != null && ci.getRowCount() <= 1 && ci.getColumnCount() > 1) return Boolean.FALSE;
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        if (cls.contains("ViewPager") || cls.contains("HorizontalScrollView")) return Boolean.FALSE;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (b.width() > b.height() * 2) return Boolean.FALSE;
        return Boolean.TRUE;
    }

    private static int scrollActionFor(AccessibilityNodeInfo n, String dir) {
        if (hasAction(n, specificScrollAction(dir))) return specificScrollAction(dir);
        if (hasAction(n, genericScrollAction(dir))) return genericScrollAction(dir);
        return 0;
    }

    /**
     * Picks what to scroll when the caller named no node: the largest container
     * that can still move in this direction. Nested scrolling is common (a
     * collapsing header around a list), and the outer container runs out long
     * before the list inside it does.
     */
    private static AccessibilityNodeInfo pickScrollable(AccessibilityNodeInfo root, final String dir) {
        final boolean vertical = dir.equals("down") || dir.equals("up");
        // [0] can scroll this way, [1] offers no scroll actions at all (gesture only), [2] exhausted
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[3];
        final long[] bestArea = new long[3];
        final Rect b = new Rect();
        walk(root, n -> {
            if (!n.isScrollable() || !n.isEnabled()) return true;
            Boolean v = scrollsVertically(n);
            if (v != null && v != vertical) return true;
            int slot = scrollActionFor(n, dir) != 0 ? 0 : hasAnyScrollAction(n) ? 2 : 1;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // On a tie the inner container wins: it is the one holding the content.
            if (area >= bestArea[slot]) {
                bestArea[slot] = area;
                best[slot] = n;
            }
            return true;
        });
        return best[0] != null ? best[0] : best[1] != null ? best[1] : best[2];
    }

    private static final class Scan {
        AccessibilityNodeInfo match;
        String matched;
        int fingerprint = 17;
    }

    /**
     * One pass that both looks for text and fingerprints what is visible.
     * Editable nodes never match: a search box holding the query is not a result.
     * When exact is false, an exact match still wins over an earlier substring match.
     */
    private static Scan scan(AccessibilityNodeInfo root, String needle, boolean exact) {
        final Scan s = new Scan();
        final String q = needle == null ? null : needle.trim().toLowerCase(Locale.ROOT);
        final Rect r = new Rect();
        final boolean[] exactHit = {false};
        walk(root, n -> {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            n.getBoundsInScreen(r);
            int h = s.fingerprint;
            h = 31 * h + (t == null ? 0 : t.toString().hashCode());
            h = 31 * h + (d == null ? 0 : d.toString().hashCode());
            h = 31 * h + r.left;
            h = 31 * h + r.top;
            h = 31 * h + r.right;
            h = 31 * h + r.bottom;
            s.fingerprint = h;
            if (q != null && !exactHit[0] && !n.isEditable()) {
                String[] td = shownText(n);
                String tl = td[0].toLowerCase(Locale.ROOT);
                String dl = td[1].toLowerCase(Locale.ROOT);
                if (tl.equals(q)) {
                    s.match = n;
                    s.matched = td[0];
                    exactHit[0] = true;
                } else if (dl.equals(q)) {
                    s.match = n;
                    s.matched = td[1];
                    exactHit[0] = true;
                } else if (!exact && s.match == null) {
                    if (tl.contains(q)) {
                        s.match = n;
                        s.matched = td[0];
                    } else if (dl.contains(q)) {
                        s.match = n;
                        s.matched = td[1];
                    }
                }
            }
            return true;
        });
        return s;
    }

    private static final class Step {
        /** False when the list had already run out in this direction and nothing was sent. */
        boolean delivered;
        /** Whether content moved; null when only a tree comparison can tell. */
        Boolean moved;
        String method;
    }

    private Step scrollStep(AccessibilityNodeInfo node, String dir) throws BridgeException {
        Step step = new Step();
        if (node != null) {
            int action = scrollActionFor(node, dir);
            if (action != 0) {
                aimCursorAt(node, false);
                long at = now();
                boolean ok = node.performAction(action);
                long took = now() - at;
                if (ok) cursorNudgeNode(node, dir);
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the scroll; it may still have moved.")
                            .withScreen();
                }
                step.delivered = true;
                step.moved = ok;
                step.method = "accessibility_scroll";
                return step;
            }
            if (hasAnyScrollAction(node)) {
                // The view drops the action for a direction it cannot scroll any further.
                step.delivered = false;
                step.moved = false;
                step.method = "accessibility_scroll";
                return step;
            }
        }

        // Gesture fallback, kept inside the scrolling area and off the keyboard:
        // a swipe across Gboard would glide-type.
        List<AccessibilityWindowInfo> ws = windowsSafe();
        int[] size = screenSize();
        Rect area = new Rect();
        int windowId = -1;
        if (node != null) {
            node.getBoundsInScreen(area);
            windowId = node.getWindowId();
        } else {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) {
                root.getBoundsInScreen(area);
                windowId = root.getWindowId();
            } else {
                area.set(0, 0, size[0], size[1]);
            }
        }
        if (!area.intersect(0, 0, size[0], size[1])) area.setEmpty();
        Rect ime = imeBounds(ws);
        if (ime != null && Rect.intersects(area, ime)) {
            if (ime.top > area.top) area.bottom = Math.min(area.bottom, ime.top);
            else area.setEmpty();
        }
        if (area.width() < 200 || area.height() < 240) {
            throw BridgeException.notSent("no_scroll_area",
                    "There is no room to swipe outside the keyboard.").withScreen();
        }
        int x1 = area.centerX(), x2 = area.centerX(), y1 = area.centerY(), y2 = area.centerY();
        int near = 28, far = 72;
        switch (dir) {
            case "up":
                y1 = area.top + area.height() * near / 100;
                y2 = area.top + area.height() * far / 100;
                break;
            case "left":
                x1 = area.left + area.width() * 20 / 100;
                x2 = area.left + area.width() * 80 / 100;
                break;
            case "right":
                x1 = area.left + area.width() * 80 / 100;
                x2 = area.left + area.width() * 20 / 100;
                break;
            default:
                y1 = area.top + area.height() * far / 100;
                y2 = area.top + area.height() * near / 100;
        }
        aimCursor(x1, y1);
        rejectIfCovered(x1, y1, windowId, false);
        rejectIfCovered(x2, y2, windowId, false);
        cursorDrag(x1, y1, x2, y2, 350);
        requireCompleted(swipe(x1, y1, x2, y2, 350));
        step.delivered = true;
        step.moved = null;
        step.method = "gesture_swipe";
        return step;
    }

    public JSONObject scroll(JSONObject p, long deadline) throws Exception {
        if (p.has("x1") || p.has("y1") || p.has("x2") || p.has("y2")) return coordinateSwipe(p);

        String dir = p.optString("direction", "down").toLowerCase(Locale.ROOT);
        if (!dir.equals("down") && !dir.equals("up") && !dir.equals("left") && !dir.equals("right")) {
            throw BridgeException.notSent("invalid_args", "direction must be down, up, left or right.");
        }
        String untilText = optStr(p, "until_text");
        boolean exact = p.optBoolean("exact", false);
        int maxScrolls = Math.max(1, Math.min(p.optInt("max_scrolls", 8), 25));
        Integer nodeId = optInt(p, "node_id");
        guardInput(false);

        AccessibilityNodeInfo root = getActiveRoot();
        AccessibilityNodeInfo node;
        if (nodeId != null) {
            node = resolveNode(nodeId);
            if (!node.isScrollable()) {
                throw BridgeException.notSent("not_scrollable", "node_id " + nodeId + " is not scrollable.")
                        .withScreen();
            }
        } else {
            node = pickScrollable(root, dir);
        }

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();
        long loopEnd = Math.min(now() + SCROLL_LOOP_BUDGET_MS, deadline - TREE_RESERVE_MS);
        long at = now();
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean budgetExhausted = false;
        String method = null;
        String stoppedBy = null;

        Scan seen = scan(root, untilText, exact);
        boolean found = untilText != null && seen.match != null;
        int rounds = untilText != null ? maxScrolls : 1;

        while (!found && scrolls < rounds) {
            // One more round costs a glide, the swipe and the settle after it.
            if (scrolls > 0 && now() + 1500 > loopEnd) {
                budgetExhausted = true;
                break;
            }
            Step step;
            try {
                step = scrollStep(node, dir);
            } catch (BridgeException e) {
                // Earlier scrolls already moved the screen; report where it stopped.
                if (scrolls == 0) throw e;
                stoppedBy = e.code;
                break;
            }
            method = step.method;
            if (!step.delivered) {
                reachedEnd = true;
                break;
            }
            scrolls++;
            at = now();
            boolean last = untilText == null;
            if (last && !p.optBoolean("return_tree", true)) {
                if (Boolean.FALSE.equals(step.moved)) reachedEnd = true;
                break;
            }
            settle(at, 200, 900);
            refreshCache();
            root = getActiveRoot();
            Scan after = scan(root, untilText, exact);
            if (untilText != null && after.match != null) {
                seen = after;
                found = true;
                break;
            }
            if (Boolean.FALSE.equals(step.moved) || after.fingerprint == seen.fingerprint) {
                reachedEnd = true;
                break;
            }
            seen = after;
            if (nodeId == null) node = pickScrollable(root, dir);
            else if (!node.refresh()) node = null;
        }

        if (scrolls == 0 && !found) {
            // Already at the end: no input went out, and saying "sent" would be a lie.
            throw BridgeException.notSent("reached_end",
                            "Nothing scrolled: the content is already at its " + dir + " end.")
                    .put("reached_end", true)
                    .put("scrolls", 0)
                    .withScreen();
        }
        out.put("outcome", BridgeException.SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if (reachedEnd) out.put("reached_end", true);
        if (budgetExhausted) out.put("budget_exhausted", true);
        if (stoppedBy != null) out.put("stopped_by", stoppedBy);
        if (untilText != null) {
            out.put("found", found);
            if (!found && !reachedEnd && !budgetExhausted && stoppedBy == null) {
                out.put("max_scrolls_reached", true);
            }
        }

        AccessibilityNodeInfo match = found ? seen.match : null;
        String matched = found ? seen.matched : null;
        if (p.optBoolean("return_tree", true)) {
            finishAction(out, before, at, p);
        } else if (match != null) {
            // The match needs an id from a live generation to be clickable.
            captureScreen(p);
        }
        if (match != null && match.refresh()) out.put("match", matchJson(match, matched));
        return out;
    }

    private JSONObject coordinateSwipe(JSONObject p) throws Exception {
        Integer x1 = optInt(p, "x1"), y1 = optInt(p, "y1"), x2 = optInt(p, "x2"), y2 = optInt(p, "y2");
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            throw BridgeException.notSent("invalid_args", "A coordinate swipe needs x1, y1, x2 and y2.");
        }
        int duration = Math.max(50, Math.min(p.optInt("duration_ms", 300), 3000));
        guardInput(true);
        int[] size = screenSize();
        for (int[] pt : new int[][] {{x1, y1}, {x2, y2}}) {
            if (pt[0] < 0 || pt[1] < 0 || pt[0] >= size[0] || pt[1] >= size[1]) {
                throw BridgeException.notSent("out_of_bounds", "(" + pt[0] + "," + pt[1]
                        + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
        }
        aimCursor(x1, y1);
        rejectIfCovered(x1, y1, -1, false);
        Snapshot before = snapshot();
        cursorDrag(x1, y1, x2, y2, duration);
        long at = now();
        requireCompleted(swipe(x1, y1, x2, y2, duration));
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "gesture_swipe_xy");
        out.put("duration_ms", duration);
        finishAction(out, before, now(), p);
        return out;
    }

    // ---------------------------------------------------------------- wait

    public JSONObject waitFor(JSONObject p, long deadline) throws Exception {
        String text = optStr(p, "text");
        String textGone = optStr(p, "text_gone");
        String pkg = optStr(p, "package");
        boolean exact = p.optBoolean("exact", false);
        if (text == null && textGone == null && pkg == null) {
            throw BridgeException.failed("invalid_args", "Provide text, text_gone or package.");
        }
        long timeout = Math.max(0, Math.min(p.optLong("timeout_ms", 5000), WAIT_MAX_MS));
        long start = now();
        long end = Math.min(start + timeout, deadline - TREE_RESERVE_MS);

        boolean matched = false;
        Scan hit = null;
        while (true) {
            refreshCache();
            // A wait can outlast the app it started in; matching text inside a
            // protected app would leak its screen one guess at a time.
            guardScreen(false);
            AccessibilityNodeInfo root = getActiveRoot();
            boolean ok = true;
            Scan s = null;
            if (pkg != null && !pkg.equals(foregroundPackage())) ok = false;
            if (ok && text != null) {
                s = scan(root, text, exact);
                if (s.match == null) ok = false;
            }
            if (ok && textGone != null && scan(root, textGone, exact).match != null) ok = false;
            if (ok) {
                matched = true;
                hit = s;
                break;
            }
            if (now() >= end) break;
            sleep(Math.min(250, Math.max(1, end - now())));
        }

        JSONObject out = new JSONObject();
        out.put("matched", matched);
        if (!matched) out.put("budget_exhausted", true);
        out.put("waited_ms", now() - start);
        if (p.optBoolean("return_tree", true)) {
            steadyScreen();
            out.put("screen", captureScreen(p));
        } else if (hit != null) {
            captureScreen(p);
        }
        if (hit != null && hit.match != null && hit.match.refresh()) {
            out.put("match", matchJson(hit.match, hit.matched));
        }
        return out;
    }

    // ---------------------------------------------------------------- global actions

    public JSONObject performGlobal(JSONObject p) throws Exception {
        String a = p.optString("action", "").toLowerCase(Locale.ROOT);
        JSONObject out = new JSONObject();
        if ("wake".equals(a)) {
            boolean wasOn = isScreenOn();
            boolean on = wasOn || wakeScreen(this);
            if (!on) {
                throw BridgeException.notSent("wake_failed",
                        "The screen stayed off: this device does not let a background service wake it.")
                        .put("screen_on", false);
            }
            out.put("outcome", BridgeException.SENT);
            out.put("screen_on", true);
            if (wasOn) out.put("already_on", true);
            out.put("is_locked", isLocked());
            return out;
        }
        int code;
        if ("back".equals(a)) code = GLOBAL_ACTION_BACK;
        else if ("home".equals(a)) code = GLOBAL_ACTION_HOME;
        else if ("recents".equals(a)) code = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(a)) code = GLOBAL_ACTION_NOTIFICATIONS;
        else throw BridgeException.notSent("invalid_args", "Unsupported global action: " + a);

        if (!isScreenOn()) throw BridgeException.notSent("screen_off", "The screen is off.");
        Snapshot before = snapshot();
        long at = now();
        if (!performGlobalAction(code)) {
            throw BridgeException.notSent("global_action_failed", "The system refused the " + a + " action.");
        }
        out.put("outcome", BridgeException.SENT);
        out.put("action", a);
        finishAction(out, before, at, p);
        return out;
    }

    /**
     * Tries to turn the screen on and reports whether it actually came on.
     * ACQUIRE_CAUSES_WAKEUP is gated by the TURN_SCREEN_ON app-op since Android 13.
     */
    @SuppressWarnings("deprecation")
    public static boolean wakeScreen(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return false;
        if (pm.isInteractive()) return true;
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "DroidPod:WakeLock");
            wl.acquire(3000);
            long end = now() + 1500;
            while (!pm.isInteractive() && now() < end) sleep(50);
            try {
                wl.release();
            } catch (RuntimeException ignored) {
            }
        } catch (Exception ignored) {
        }
        return pm.isInteractive();
    }
}
