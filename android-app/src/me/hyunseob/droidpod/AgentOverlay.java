package me.hyunseob.droidpod;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shows that a remote agent holds the screen, in a TYPE_ACCESSIBILITY_OVERLAY
 * window that never takes touch or focus:
 *   1. Edge glow. A blue line on the real display outline (per-corner radii)
 *      with a halo falling off inward. A brighter segment travels clockwise
 *      around the whole outline at an even speed, measured along the true arc
 *      length, so it never slows in a corner and has no seam.
 *   2. Status label. One small pill reading "<agent> is controlling", above the
 *      navigation inset. When an input lands near it, it slides up to sit just
 *      above the input, so it never covers the app's top bar; only when that
 *      would take it far up the screen (a long swipe) does it go under the top
 *      inset instead.
 *   3. Agent cursor. One arrow pointer whose tip is the touch point. Before an
 *      input it glides from where it was to the target, and the caller waits
 *      for it to arrive (see glideTo). It then compresses for the press, follows
 *      a swipe along its real path, or nudges for a node scroll, and dims once
 *      it has been still for a moment.
 *
 * Rendering: API 33+ draws the glow with an AGSL RuntimeShader confined to four
 * edge bands; older releases, software canvases and shader failures use stacked
 * strokes with the highlight cut from the outline by PathMeasure. Nothing is
 * allocated while drawing.
 *
 * Frame cadence: display rate while the cursor, the label or a fade is moving,
 * because a sharp pointer crossing the screen shows every dropped frame. While
 * the lease is only held the sole motion is the highlight, a soft blob several
 * hundred pixels long moving about 800 dp/s; that is drawn at roughly 60 fps
 * (every second vsync on a 120 Hz panel), which keeps it smooth at half the
 * composition work. Frames stop once the overlay has faded out and its view
 * has been removed.
 *
 * Coordinates are screen coordinates, the same space dispatchGesture uses. The
 * window is filtered out of PhoneAccessibilityService.windowsSafe() by title.
 */
public final class AgentOverlay {
    private static final String TAG = "DroidPod";
    public static final String WINDOW_TITLE = "DroidPodOverlay";

    // ------------------------------------------------------------- lifecycle
    private static final long DEFAULT_IDLE_TTL_MS = 10_000L;
    /** Master fade when control begins / when the lease expires. */
    private static final long FADE_IN_MS = 180L;
    private static final long FADE_OUT_MS = 240L;
    /** Shortest time an action keeps the glow lifted, so quick calls still register. */
    private static final long ACTION_MIN_MS = 360L;
    private static final float ENERGY_RISE_SEC = 0.16f;
    private static final float ENERGY_FALL_SEC = 0.70f;
    /** Frame rate while only the highlight is moving. */
    private static final float HOLD_FPS = 60f;

    // ------------------------------------------------------------- edge glow
    /** One lap of the highlight around the display outline. */
    private static final long SHIMMER_PERIOD_MS = 3200L;
    /** Length of the highlight as a share of the perimeter. */
    private static final float SHIMMER_SPAN = 0.15f;
    private static final float CORE_DP = 2.75f;
    private static final float HALO_DP = 18f;
    private static final float HALO_HI_DP = 22f;
    /** Head and tail of the highlight as shares of its length; the rest is the plateau. */
    private static final float HEAD_SOFT = 0.20f;
    private static final float TAIL_FROM = 0.42f;

    // The halo is a deep blue, which is what shows on a light app; the line on
    // the edge is a lighter blue, which is what shows on a dark one. Both
    // brighten inside the travelling highlight. The shader repeats these values.
    private static final int GLOW_BASE = 0xFF1F6FEB;
    private static final int GLOW_HI = 0xFF2E90FF;
    private static final int GLOW_CORE = 0xFF3888FF;
    private static final int GLOW_CORE_HI = 0xFF80C7FF;
    private static final float CORE_ALPHA_HOLD = 0.46f;
    private static final float CORE_ALPHA_ACT = 0.55f;
    private static final float CORE_ALPHA_HI_HOLD = 0.82f;
    private static final float CORE_ALPHA_HI_ACT = 0.90f;
    private static final float HALO_ALPHA_HOLD = 0.32f;
    private static final float HALO_ALPHA_ACT = 0.38f;
    private static final float HALO_ALPHA_HI = 0.68f;

    private static final float[] FALLBACK_HALO_DP = {18f, 10f, 5f};
    private static final float[] FALLBACK_HALO_ALPHA = {0.09f, 0.11f, 0.12f};
    private static final int FALLBACK_SLICES = 10;

    // ----------------------------------------------------------------- label
    private static final int LABEL_FILL = 0xFF0B1220;
    private static final int LABEL_TEXT = 0xFFF3F7FF;
    private static final int LABEL_DOT = 0xFF5AB0FF;
    private static final long LABEL_ENTER_MS = 260L;
    private static final long LABEL_FLIP_OUT_MS = 90L;
    private static final long LABEL_FLIP_IN_MS = 140L;
    /** A short lift above an input slides; anything farther fades out and back in. */
    private static final long LABEL_LIFT_MS = 220L;
    /** Clearance between the label and the input it moved out of the way of. */
    private static final float LABEL_CLEAR_DP = 28f;
    /** Past this the label stops lifting and goes under the top inset. */
    private static final float LABEL_LIFT_MAX_DP = 140f;

    // ---------------------------------------------------------------- cursor
    /** A glide never takes less or more than this, whatever the distance. */
    private static final long GLIDE_MIN_MS = 200L;
    private static final long GLIDE_MAX_MS = 280L;
    /** The first glide of a session: a short hop in from beside the target. */
    private static final long FIRST_GLIDE_MS = 200L;
    /** Hard cap on what glideTo adds to an input, however busy the main thread is. */
    public static final long GLIDE_CAP_MS = 300L;
    /** How long glideTo waits for the main thread to take the glide before giving up on it. */
    private static final long GLIDE_HANDOFF_MS = 100L;
    private static final long CURSOR_FADE_MS = 140L;
    private static final long PRESS_DOWN_MS = 90L;
    /** Even a short tap stays visibly pressed this long before it springs back. */
    private static final long PRESS_MIN_HOLD_MS = 60L;
    private static final long PRESS_UP_MS = 170L;
    private static final float PRESS_SCALE = 0.70f;
    /** easeOutBack overshoot for the spring back up. */
    private static final float PRESS_OVERSHOOT = 1.6f;
    /**
     * Click burst: a soft filled glow under the pointer tip. It grows while the
     * contact is down, holds for a long press, and spreads out and fades on release.
     */
    private static final long BURST_GROW_MS = 180L;
    private static final long BURST_OUT_MS = 300L;
    private static final float BURST_HOLD_DP = 20f;
    private static final float BURST_MAX_DP = 34f;
    private static final float BURST_HOLD_ALPHA = 0.62f;
    private static final int CURSOR_FILL_PRESSED = 0xFF8FC6FF;
    /** A node long click has no finger time of its own; hold this long to tell it from a click. */
    public static final long NODE_LONG_HOLD_MS = 420L;
    private static final float NUDGE_DP = 14f;
    private static final long NUDGE_OUT_MS = 200L;
    private static final long NUDGE_HOLD_MS = 50L;
    private static final long NUDGE_BACK_MS = 180L;
    private static final long IDLE_DIM_AFTER_MS = 700L;
    private static final float IDLE_DIM_ALPHA = 0.45f;
    /** Afterimage behind the pointer on a fast swipe. */
    private static final long TRAIL_MS = 55L;
    private static final float TRAIL_MIN_DP_PER_MS = 1.0f;

    private static final int CURSOR_FILL = 0xFF2E86FF;
    private static final int CURSOR_OUTLINE = 0xFFFFFFFF;
    private static final int CURSOR_INK = 0xFF06101F;
    private static final float CURSOR_SIZE_DP = 20f;
    private static final float CURSOR_OUTLINE_DP = 1.75f;

    private static final int MOTION_NONE = 0;
    private static final int MOTION_GLIDE = 1;
    private static final int MOTION_DRAG = 2;
    private static final int MOTION_NUDGE = 3;

    private static final float HALF_PI = (float) (Math.PI / 2.0);

    /**
     * Edge glow. The signed distance to the display's rounded rectangle drives
     * the line and the halo. s is the fragment's position along the outline in
     * pixels, clockwise from the end of the top-left corner: straight runs add
     * their length and corners add radius times angle, so a step in s is the
     * same distance on screen everywhere. The highlight is a window on how far
     * a fragment sits behind uHead, taken modulo the perimeter, which is what
     * keeps it seamless. Output is premultiplied.
     */
    private static final String EDGE_AGSL =
            "uniform float2 uSize;\n"
            + "uniform float4 uRadii;\n"
            + "uniform float4 uPRadii;\n"
            + "uniform float4 uEdgeStart;\n"
            + "uniform float4 uArcStart;\n"
            + "uniform float uPerimeter;\n"
            + "uniform float uHead;\n"
            + "uniform float uSpan;\n"
            + "uniform float uDensity;\n"
            + "uniform float uAlpha;\n"
            + "uniform float uEnergy;\n"
            + "\n"
            + "float sdRoundBox(float2 p, float2 b, float r) {\n"
            + "    float2 q = abs(p) - b + float2(r, r);\n"
            + "    return length(max(q, float2(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float2 hs = uSize * 0.5;\n"
            + "    float2 p = fragCoord - hs;\n"
            + "    float r = p.x < 0.0 ? (p.y < 0.0 ? uRadii.x : uRadii.w)\n"
            + "                        : (p.y < 0.0 ? uRadii.y : uRadii.z);\n"
            + "    r = min(r, min(hs.x, hs.y));\n"
            + "    float d = -sdRoundBox(p, hs, r);\n"
            + "    float inside = clamp(d + 1.0, 0.0, 1.0);\n"
            + "    d = max(d, 0.0);\n"
            + "    float u = uDensity;\n"
            + "    float e = uEnergy;\n"
            + "\n"
            + "    float x = fragCoord.x;\n"
            + "    float y = fragCoord.y;\n"
            + "    float w = uSize.x;\n"
            + "    float h = uSize.y;\n"
            + "    float rTL = uPRadii.x;\n"
            + "    float rTR = uPRadii.y;\n"
            + "    float rBR = uPRadii.z;\n"
            + "    float rBL = uPRadii.w;\n"
            + "    float s = 0.0;\n"
            + "    if (x >= w - rTR && y <= rTR) {\n"
            + "        s = uArcStart.x + rTR * atan(x - (w - rTR), rTR - y + 0.0001);\n"
            + "    } else if (x >= w - rBR && y >= h - rBR) {\n"
            + "        s = uArcStart.y + rBR * atan(y - (h - rBR), x - (w - rBR) + 0.0001);\n"
            + "    } else if (x <= rBL && y >= h - rBL) {\n"
            + "        s = uArcStart.z + rBL * atan(rBL - x, y - (h - rBL) + 0.0001);\n"
            + "    } else if (x <= rTL && y <= rTL) {\n"
            + "        s = uArcStart.w + rTL * atan(rTL - y, rTL - x + 0.0001);\n"
            + "    } else {\n"
            + "        float dt = y;\n"
            + "        float db = h - y;\n"
            + "        float dl = x;\n"
            + "        float dr = w - x;\n"
            + "        float m = min(min(dt, db), min(dl, dr));\n"
            + "        if (m == dt) {\n"
            + "            s = uEdgeStart.x + (x - rTL);\n"
            + "        } else if (m == dr) {\n"
            + "            s = uEdgeStart.y + (y - rTR);\n"
            + "        } else if (m == db) {\n"
            + "            s = uEdgeStart.z + (w - rBR - x);\n"
            + "        } else {\n"
            + "            s = uEdgeStart.w + (h - rBL - y);\n"
            + "        }\n"
            + "    }\n"
            + "\n"
            + "    float c = mod(uHead - s, uPerimeter) / uSpan;\n"
            + "    float hl = smoothstep(0.0, " + HEAD_SOFT + ", c) * (1.0 - smoothstep(" + TAIL_FROM + ", 1.0, c));\n"
            + "\n"
            + "    float coreW = " + CORE_DP + " * u;\n"
            + "    float core = 1.0 - smoothstep(coreW - 0.6 * u, coreW + 0.6 * u, d);\n"
            + "    float q = clamp(1.0 - d / (mix(" + HALO_DP + ", " + HALO_HI_DP + ", hl) * u), 0.0, 1.0);\n"
            + "    float halo = q * q;\n"
            + "    float coreA = mix(mix(" + CORE_ALPHA_HOLD + ", " + CORE_ALPHA_ACT + ", e),\n"
            + "                      mix(" + CORE_ALPHA_HI_HOLD + ", " + CORE_ALPHA_HI_ACT + ", e), hl);\n"
            + "    float haloA = mix(mix(" + HALO_ALPHA_HOLD + ", " + HALO_ALPHA_ACT + ", e), " + HALO_ALPHA_HI + ", hl);\n"
            + "\n"
            + "    float3 col = mix(float3(0.122, 0.435, 0.922), float3(0.180, 0.565, 1.0), hl);\n"
            + "    col = mix(col, mix(float3(0.220, 0.533, 1.0), float3(0.502, 0.780, 1.0), hl), core);\n"
            + "    float a = mix(haloA * halo, coreA, core);\n"
            + "    a = clamp(a, 0.0, 1.0) * inside * uAlpha;\n"
            + "    return half4(half3(col * a), half(a));\n"
            + "}\n";

    private final AccessibilityService service;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float density;

    /**
     * Whether the overlay is up, readable from any thread so glideTo can return
     * without touching the main thread when there is nothing to wait for.
     * Callers set it early; the main thread writes the settled value.
     */
    private volatile boolean shownHint;
    private volatile boolean suppressedHint;

    // Everything below is touched on the main thread only.
    private OverlayView view;
    private boolean attached;
    private boolean suppressed;

    private boolean inFlight;
    private boolean visible;
    private long shownAt;
    private long fadeOutAt;
    private long activeUntil;

    private final Runnable expireTask = this::beginFadeOut;
    private final Runnable detachTask = this::detachNow;

    public AgentOverlay(AccessibilityService service) {
        this.service = service;
        this.wm = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = service.getResources().getDisplayMetrics();
        this.density = dm.density > 0 ? dm.density : 2f;
    }

    // ------------------------------------------------------------ lease state

    /**
     * An agent started an action: show the overlay if needed and lift the glow.
     * The action name is part of the caller's contract; nothing is drawn from it.
     */
    public void onActionStart(String callerName, String action) {
        final String owner = sanitizeOwner(callerName);
        shownHint = true;
        main.post(() -> {
            main.removeCallbacks(expireTask);
            main.removeCallbacks(detachTask);
            long now = SystemClock.uptimeMillis();
            inFlight = true;
            activeUntil = now + ACTION_MIN_MS;
            fadeOutAt = 0L;
            boolean fresh = !visible;
            if (fresh) {
                visible = true;
                shownAt = now;
            }
            shownHint = true;
            ensureAttached();
            if (view != null) {
                if (fresh) view.resetForShow(now);
                view.setOwner(owner);
                view.setVisibility(suppressed ? View.INVISIBLE : View.VISIBLE);
                view.postInvalidateOnAnimation();
            }
        });
    }

    /** The action finished; the overlay stays in its held state until the lease runs out. */
    public void onActionEnd(long leaseTtlMs) {
        final long holdMs = leaseTtlMs > 0 ? leaseTtlMs : DEFAULT_IDLE_TTL_MS;
        main.post(() -> {
            inFlight = false;
            if (!visible) return;
            main.removeCallbacks(expireTask);
            main.postDelayed(expireTask, holdMs);
            if (view != null) view.postInvalidateOnAnimation();
        });
    }

    /** Removes the overlay right away (pause, revoke, sensitive app, or the setting turned off). */
    public void hideNow() {
        shownHint = false;
        main.post(() -> {
            main.removeCallbacks(expireTask);
            inFlight = false;
            detachNow();
        });
    }

    /**
     * Blanks the overlay while phone_screenshot captures, so the agent sees the
     * app screen without the glow, the label or the cursor.
     */
    public void suppressForScreenshot(boolean suppress) {
        suppressedHint = suppress;
        final boolean[] wasAttached = new boolean[1];
        Runnable apply = () -> {
            suppressed = suppress;
            wasAttached[0] = attached;
            if (view != null && attached) {
                view.setVisibility(suppress ? View.INVISIBLE : View.VISIBLE);
                if (!suppress) view.postInvalidateOnAnimation();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> {
            apply.run();
            latch.countDown();
        });
        try {
            if (latch.await(300, TimeUnit.MILLISECONDS) && suppress && wasAttached[0]) {
                // Give SurfaceFlinger one vsync to drop the hidden layer before capture.
                Thread.sleep(40);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public void destroy() {
        hideNow();
    }

    // ----------------------------------------------------------- agent cursor

    /**
     * Glides the cursor to a screen point and blocks until it gets there, so
     * the caller can dispatch the real input as the pointer arrives.
     *
     * Returns the time spent waiting, never more than GLIDE_CAP_MS. It returns
     * 0 without waiting when there is no glide to watch: the overlay is not up
     * (indicator off, hidden, never shown), it is blanked for a screenshot, the
     * cursor is already on the point, or this is the main thread. The wait is a
     * bounded sleep on the calling thread and takes no lock, so it cannot
     * deadlock with the main looper; if the main thread does not pick the glide
     * up within GLIDE_HANDOFF_MS the glide is dropped and the next press simply
     * places the cursor.
     */
    public long glideTo(int x, int y) {
        return glide(x, y, false, 0f, 0f, 0f, 0f);
    }

    /**
     * Like glideTo for the centre of bounds, except that a cursor already
     * resting inside bounds stays where it is. For typing, where the field as a
     * whole is the target.
     */
    public long glideInto(Rect bounds) {
        if (bounds == null || bounds.isEmpty()) return 0L;
        return glide(bounds.exactCenterX(), bounds.exactCenterY(), true,
                bounds.left, bounds.top, bounds.right, bounds.bottom);
    }

    private long glide(final float x, final float y, final boolean hasKeep,
            final float kl, final float kt, final float kr, final float kb) {
        if (!shownHint || suppressedHint) return 0L;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startGlide(x, y, hasKeep, kl, kt, kr, kb);
            return 0L;
        }
        final long t0 = SystemClock.uptimeMillis();
        final GlideTicket ticket = new GlideTicket();
        main.post(() -> {
            if (ticket.state.compareAndSet(GlideTicket.PENDING, GlideTicket.TAKEN)) {
                ticket.durationMs = startGlide(x, y, hasKeep, kl, kt, kr, kb);
                ticket.startedAt = SystemClock.uptimeMillis();
            }
            ticket.latch.countDown();
        });
        try {
            if (!ticket.latch.await(GLIDE_HANDOFF_MS, TimeUnit.MILLISECONDS)) {
                if (ticket.state.compareAndSet(GlideTicket.PENDING, GlideTicket.DROPPED)) {
                    // The main thread is busy; do not hold the input up for it.
                    return SystemClock.uptimeMillis() - t0;
                }
                // It was taken in the same instant; the result is a moment away.
                ticket.latch.await(20, TimeUnit.MILLISECONDS);
            }
            long arrival = ticket.startedAt + ticket.durationMs;
            long left = Math.min(arrival, t0 + GLIDE_CAP_MS) - SystemClock.uptimeMillis();
            if (ticket.durationMs > 0 && left > 0) Thread.sleep(left);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return SystemClock.uptimeMillis() - t0;
    }

    private long startGlide(float x, float y, boolean hasKeep, float kl, float kt, float kr, float kb) {
        if (!visible || suppressed || !attached || view == null) return 0L;
        return view.cursorGlide(SystemClock.uptimeMillis(), x, y, hasKeep, kl, kt, kr, kb);
    }

    /**
     * The pointer presses at a screen point for holdMs, the real contact time
     * (a tap, a long press, or a short stand-in for a node action), then lets go.
     */
    public void press(int x, int y, long holdMs) {
        if (!shownHint) return;
        main.post(() -> {
            if (!visible || view == null) return;
            view.cursorPress(SystemClock.uptimeMillis(), x, y, holdMs);
        });
    }

    /** The pointer presses at the start and follows the gesture to its end over durationMs. */
    public void drag(int x1, int y1, int x2, int y2, long durationMs) {
        if (!shownHint) return;
        main.post(() -> {
            if (!visible || view == null) return;
            view.cursorDrag(SystemClock.uptimeMillis(), x1, y1, x2, y2, durationMs);
        });
    }

    /**
     * A scroll action on a node, which has no finger path: the pointer at
     * (x, y) nudges in the direction given by the signs of dx and dy and comes back.
     */
    public void nudge(int x, int y, int dx, int dy) {
        if (!shownHint) return;
        main.post(() -> {
            if (!visible || view == null) return;
            view.cursorNudge(SystemClock.uptimeMillis(), x, y, Math.signum(dx), Math.signum(dy));
        });
    }

    private static final class GlideTicket {
        static final int PENDING = 0;
        static final int TAKEN = 1;
        static final int DROPPED = 2;

        final AtomicInteger state = new AtomicInteger(PENDING);
        final CountDownLatch latch = new CountDownLatch(1);
        // Written on the main thread before the latch opens.
        long startedAt;
        long durationMs;
    }

    // -------------------------------------------------------------- lifecycle

    private void beginFadeOut() {
        if (!visible || inFlight) return;
        fadeOutAt = SystemClock.uptimeMillis();
        main.removeCallbacks(detachTask);
        // The view detaches itself when the fade completes; this only fires if
        // frames stopped arriving (screen off, or hidden for a screenshot).
        main.postDelayed(detachTask, FADE_OUT_MS + 160L);
        if (view != null) view.postInvalidateOnAnimation();
    }

    private void ensureAttached() {
        if (attached || wm == null) return;
        try {
            if (view == null) view = new OverlayView(service);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.setTitle(WINDOW_TITLE);
            // The overlay runs its own enter and exit; hideNow must be instant.
            lp.windowAnimations = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                // Cover the whole display, including the bar regions and every
                // cutout, so the line sits on the physical edge and view
                // coordinates equal screen coordinates.
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                Api30.fitNothing(lp);
            } else {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            wm.addView(view, lp);
            attached = true;
        } catch (Throwable t) {
            Log.w(TAG, "Could not attach AgentOverlay: " + t.getMessage());
            attached = false;
        }
    }

    private void detachNow() {
        main.removeCallbacks(detachTask);
        visible = false;
        shownHint = false;
        fadeOutAt = 0L;
        if (view != null) view.clearCursor();
        if (!attached || view == null || wm == null) {
            attached = false;
            return;
        }
        try {
            wm.removeViewImmediate(view);
        } catch (Throwable ignored) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored2) {
            }
        } finally {
            attached = false;
        }
    }

    private String sanitizeOwner(String name) {
        if (name == null) return service.getString(R.string.overlay_default_agent);
        String s = name.replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) return service.getString(R.string.overlay_default_agent);
        // The label ellipsizes to the room it has; this only bounds the measuring work.
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    // ----------------------------------------------------------- math helpers

    private float dp(float v) {
        return v * density;
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float easeOutCubic(float t) {
        float u = 1f - clamp01(t);
        return 1f - u * u * u;
    }

    /** Overshoots past 1 and settles back: a small spring. */
    private static float easeOutBack(float t) {
        float u = clamp01(t) - 1f;
        float c = PRESS_OVERSHOOT;
        return 1f + (c + 1f) * u * u * u + c * u * u;
    }

    private static int lerpColor(int from, int to, float t) {
        t = clamp01(t);
        int a = Math.round(lerp((from >>> 24) & 0xFF, (to >>> 24) & 0xFF, t));
        int r = Math.round(lerp((from >> 16) & 0xFF, (to >> 16) & 0xFF, t));
        int g = Math.round(lerp((from >> 8) & 0xFF, (to >> 8) & 0xFF, t));
        int b = Math.round(lerp(from & 0xFF, to & 0xFF, t));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static float smooth(float t) {
        t = clamp01(t);
        return t * t * (3f - 2f * t);
    }

    /**
     * Glide easing: a cubic ease-out, so the pointer decelerates into the
     * target, with the first fifth softened so it does not jump off its mark.
     */
    private static float glideEase(float t) {
        return easeOutCubic(t) * smooth(t / 0.2f);
    }

    /** The highlight's brightness at c, the distance behind its head as a share of its length. */
    private static float highlightAt(float c) {
        if (c <= 0f || c >= 1f) return 0f;
        return smooth(c / HEAD_SOFT) * (1f - smooth((c - TAIL_FROM) / (1f - TAIL_FROM)));
    }

    // ------------------------------------------------------ API-gated helpers
    // Kept in separate classes so newer framework types are only resolved on
    // devices that actually have them.

    private static final class Api30 {
        static void fitNothing(WindowManager.LayoutParams lp) {
            lp.setFitInsetsTypes(0);
        }

        /** out: top bar inset, bottom bar inset, keyboard inset. */
        static void readInsets(WindowInsets insets, int[] out) {
            android.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars()
                            | WindowInsets.Type.displayCutout());
            out[0] = bars.top;
            out[1] = bars.bottom;
            out[2] = insets.getInsets(WindowInsets.Type.ime()).bottom;
        }
    }

    private static final class Api31 {
        private static final int[] POSITIONS = {
                RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT,
                RoundedCorner.POSITION_BOTTOM_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT};

        static boolean readCornerRadii(WindowInsets insets, float[] out) {
            boolean any = false;
            for (int i = 0; i < 4; i++) {
                RoundedCorner rc = insets.getRoundedCorner(POSITIONS[i]);
                out[i] = rc != null ? Math.max(0, rc.getRadius()) : 0f;
                any |= out[i] > 0f;
            }
            return any;
        }
    }

    private static final class Api33 {
        static Shader create() {
            return new android.graphics.RuntimeShader(EDGE_AGSL);
        }

        /** Everything that only changes with the display's size or insets. */
        static void setGeometry(Shader shader, float w, float h, float[] radii, float[] pRadii,
                float[] edgeStart, float[] arcStart, float perimeter, float span, float density) {
            android.graphics.RuntimeShader rs = (android.graphics.RuntimeShader) shader;
            rs.setFloatUniform("uSize", w, h);
            rs.setFloatUniform("uRadii", radii[0], radii[1], radii[2], radii[3]);
            rs.setFloatUniform("uPRadii", pRadii[0], pRadii[1], pRadii[2], pRadii[3]);
            rs.setFloatUniform("uEdgeStart", edgeStart[0], edgeStart[1], edgeStart[2], edgeStart[3]);
            rs.setFloatUniform("uArcStart", arcStart[0], arcStart[1], arcStart[2], arcStart[3]);
            rs.setFloatUniform("uPerimeter", perimeter);
            rs.setFloatUniform("uSpan", span);
            rs.setFloatUniform("uDensity", density);
        }

        static void setFrame(Shader shader, float head, float alpha, float energy) {
            android.graphics.RuntimeShader rs = (android.graphics.RuntimeShader) shader;
            rs.setFloatUniform("uHead", head);
            rs.setFloatUniform("uAlpha", alpha);
            rs.setFloatUniform("uEnergy", energy);
        }
    }

    // ------------------------------------------------------------------- view

    private final class OverlayView extends View {
        // --- geometry (recomputed on size / inset changes)
        private boolean geometryDirty = true;
        private int geoW;
        private int geoH;
        /** Top-left, top-right, bottom-right, bottom-left. */
        private final float[] radii = new float[4];
        private final float[] radii8 = new float[8];
        /** Corner radii for measuring along the outline: never smaller than the halo. */
        private final float[] pRadii = new float[4];
        /** Where the top, right, bottom and left straight runs begin along the outline. */
        private final float[] edgeStart = new float[4];
        /** Where the top-right, bottom-right, bottom-left and top-left corners begin. */
        private final float[] arcStart = new float[4];
        private float perimeter = 1f;
        /** The highlight starts each session at the top centre. */
        private float headOrigin;
        private final int[] insetScratch = new int[3];
        private float insetTop;
        private float insetBottom;
        private long idleFrameDelayMs;

        // --- animation state
        private long lastFrameAt;
        private long enterAt;
        private float presence;
        private float energy;

        // --- edge glow
        private Shader edgeRuntime;
        private boolean edgeRuntimeFailed;
        private boolean edgeUniformsDirty = true;
        private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edgeStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path edgePath = new Path();
        private final Path segPath = new Path();
        private final PathMeasure edgeMeasure = new PathMeasure();
        private float edgePathLength;
        private boolean edgePathDirty = true;

        // --- status label
        private final Paint labelFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelRim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF labelBottomRect = new RectF();
        private final RectF labelTopRect = new RectF();
        private final float labelBaselineShift;
        private String shownOwner = "";
        private String labelText = "";
        private boolean labelDirty = true;
        // Where the label rests: at the bottom, lifted above an input by labelLift
        // pixels, or under the top inset. A move animates from the previous rest.
        private static final int LABEL_BOTTOM = 0, LABEL_LIFTED = 1, LABEL_TOP = 2;
        private int labelMode = LABEL_BOTTOM;
        private float labelLift;
        private int labelFromMode = LABEL_BOTTOM;
        private float labelFromLift;
        private long labelMoveAt;
        /** The top edge the label was last drawn at, so a move starts from there. */
        private float labelShownTop = Float.NaN;
        /** The points of the latest input, kept until the label has been laid out against them. */
        private boolean targetPending;
        private float tgtX1, tgtY1, tgtX2, tgtY2;

        // --- cursor
        private final Path cursorPath = new Path();
        private final Paint cursorFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorOutline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorInk = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint burstPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** The burst gradient is built at its largest radius and scaled down per frame. */
        private final float burstMax;
        private boolean burstOn;
        private long burstStart;
        private long burstRelease;
        /** Where the burst sits, in screen coordinates: under the tip while pressed, then left behind. */
        private float burstX, burstY;
        private final float cursorExtent;
        private final int[] locOnScreen = new int[2];
        private boolean curOn;
        /** Where the cursor rests once its motion is done, in screen coordinates. */
        private float curX, curY;
        private int motion = MOTION_NONE;
        private float mx0, my0, mx1, my1;
        private long mStart;
        private long mDur;
        private long curShownAt;
        private long pressAt;
        private long releaseAt;
        /** When the cursor last stopped doing anything; it dims a while after. */
        private long busyUntil;
        private float curDim = 1f;
        private boolean trailOn;
        private float trailAngleDeg;
        /** The cursor's position this frame. */
        private float posX, posY;

        OverlayView(Context ctx) {
            super(ctx);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setClickable(false);
            setFocusable(false);

            edgePaint.setStyle(Paint.Style.FILL);
            edgeStroke.setStyle(Paint.Style.STROKE);
            edgeStroke.setStrokeCap(Paint.Cap.BUTT);

            labelFill.setStyle(Paint.Style.FILL);
            labelRim.setStyle(Paint.Style.STROKE);
            labelRim.setStrokeWidth(Math.max(1f, dp(1f)));
            dotPaint.setStyle(Paint.Style.FILL);
            // 12.5sp, but a very large system font must not turn the pill into a banner.
            float fontScale = Math.min(1.3f, Math.max(0.85f, getResources().getConfiguration().fontScale));
            labelPaint.setTextSize(dp(12.5f) * fontScale);
            labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            labelPaint.setLetterSpacing(0.01f);
            Paint.FontMetrics fm = labelPaint.getFontMetrics();
            labelBaselineShift = -(fm.ascent + fm.descent) / 2f;

            // An arrowhead symmetric about its diagonal, pointing up and left.
            // The outline is a round-joined stroke centred on this path, so the
            // path starts half a stroke in: the outline's tip is the origin.
            float s = dp(CURSOR_SIZE_DP);
            float o = dp(CURSOR_OUTLINE_DP) * 0.7071f;
            cursorPath.moveTo(o, o);
            cursorPath.lineTo(o + 0.28f * s, o + 0.92f * s);
            cursorPath.lineTo(o + 0.44f * s, o + 0.44f * s);
            cursorPath.lineTo(o + 0.92f * s, o + 0.28f * s);
            cursorPath.close();
            cursorExtent = o + s + dp(4f);
            cursorFill.setStyle(Paint.Style.FILL);
            cursorFill.setColor(CURSOR_FILL);
            cursorOutline.setStyle(Paint.Style.STROKE);
            cursorOutline.setStrokeJoin(Paint.Join.ROUND);
            cursorOutline.setStrokeWidth(dp(CURSOR_OUTLINE_DP) * 2f);
            cursorOutline.setColor(CURSOR_OUTLINE);
            cursorInk.setStyle(Paint.Style.STROKE);
            cursorInk.setStrokeJoin(Paint.Join.ROUND);
            cursorInk.setStrokeWidth(dp(CURSOR_OUTLINE_DP) * 2f + dp(1.5f));
            cursorInk.setColor(withAlpha(CURSOR_INK, 0.30f));

            // White at the touch point, a blue rim, then nothing: reads on dark and light content.
            burstMax = dp(BURST_MAX_DP);
            burstPaint.setStyle(Paint.Style.FILL);
            burstPaint.setShader(new RadialGradient(0f, 0f, burstMax,
                    new int[] {0xFFFFFFFF, withAlpha(0xFFFFFFFF, 0.55f),
                            withAlpha(GLOW_HI, 0.55f), withAlpha(GLOW_HI, 0f)},
                    new float[] {0f, 0.38f, 0.72f, 1f}, Shader.TileMode.CLAMP));
            // Drawn in a frame scaled so that x runs from -1 (the tail) to 0 (the pointer).
            trailPaint.setStyle(Paint.Style.FILL);
            trailPaint.setShader(new LinearGradient(-1f, 0f, 0f, 0f,
                    withAlpha(GLOW_HI, 0f), withAlpha(GLOW_HI, 0.42f), Shader.TileMode.CLAMP));
        }

        // ------------------------------------------------- session control

        /** A new session: entrance from zero, label at the bottom, no cursor yet. */
        void resetForShow(long now) {
            lastFrameAt = 0L;
            enterAt = now;
            presence = 0f;
            energy = 0f;
            labelMode = LABEL_BOTTOM;
            labelLift = 0f;
            labelMoveAt = 0L;
            labelShownTop = Float.NaN;
            targetPending = false;
            clearCursor();
        }

        void clearCursor() {
            curOn = false;
            motion = MOTION_NONE;
            pressAt = 0L;
            releaseAt = 0L;
            burstOn = false;
            trailOn = false;
            curDim = 1f;
        }

        private void startBurst(long now, long release, float x, float y) {
            burstOn = true;
            burstStart = now;
            burstRelease = release;
            burstX = x;
            burstY = y;
        }

        void setOwner(String owner) {
            if (owner.equals(shownOwner)) return;
            shownOwner = owner;
            labelDirty = true;
        }

        // --------------------------------------------------- cursor input
        // Main thread, outside of drawing.

        long cursorGlide(long now, float x, float y, boolean hasKeep,
                float kl, float kt, float kr, float kb) {
            noteTarget(x, y, x, y);
            if (!curOn) {
                // The first input: fade in a short hop away, on the side with room.
                float ox = dp(34f) * (geoW > 0 && x > geoW - dp(64f) ? -1f : 1f);
                float oy = dp(44f) * (geoH > 0 && y > geoH - dp(96f) ? -1f : 1f);
                curOn = true;
                curShownAt = now;
                curDim = 1f;
                startMotion(MOTION_GLIDE, x + ox, y + oy, x, y, now, FIRST_GLIDE_MS);
                return FIRST_GLIDE_MS;
            }
            samplePosition(now);
            if (motion == MOTION_NUDGE && Math.hypot(x - curX, y - curY) < dp(2f)) {
                // Still settling back onto this very point after a scroll; nothing to wait for.
                return 0L;
            }
            if (hasKeep && motion == MOTION_NONE
                    && posX >= kl && posX <= kr && posY >= kt && posY <= kb) {
                busyUntil = Math.max(busyUntil, now);
                postInvalidateOnAnimation();
                return 0L;
            }
            float dist = (float) Math.hypot(x - posX, y - posY);
            if (dist < dp(2f)) {
                motion = MOTION_NONE;
                curX = x;
                curY = y;
                busyUntil = Math.max(busyUntil, now);
                postInvalidateOnAnimation();
                return 0L;
            }
            long dur = Math.round(170f + 0.14f * dist / density);
            dur = Math.max(GLIDE_MIN_MS, Math.min(GLIDE_MAX_MS, dur));
            startMotion(MOTION_GLIDE, posX, posY, x, y, now, dur);
            return dur;
        }

        void cursorPress(long now, float x, float y, long holdMs) {
            noteTarget(x, y, x, y);
            placeAt(now, x, y);
            pressAt = now;
            releaseAt = now + Math.max(holdMs, PRESS_DOWN_MS + PRESS_MIN_HOLD_MS);
            busyUntil = releaseAt + PRESS_UP_MS;
            startBurst(now, releaseAt, x, y);
            postInvalidateOnAnimation();
        }

        void cursorDrag(long now, float x1, float y1, float x2, float y2, long durationMs) {
            noteTarget(x1, y1, x2, y2);
            placeAt(now, x1, y1);
            long dur = Math.max(1L, durationMs);
            startMotion(MOTION_DRAG, x1, y1, x2, y2, now, dur);
            pressAt = now;
            releaseAt = now + Math.max(dur, PRESS_DOWN_MS);
            busyUntil = releaseAt + PRESS_UP_MS;
            startBurst(now, releaseAt, x1, y1);
            float dist = (float) Math.hypot(x2 - x1, y2 - y1);
            trailOn = dist / density / dur >= TRAIL_MIN_DP_PER_MS;
            trailAngleDeg = (float) Math.toDegrees(Math.atan2(y2 - y1, x2 - x1));
        }

        void cursorNudge(long now, float x, float y, float sx, float sy) {
            noteTarget(x, y, x, y);
            placeAt(now, x, y);
            startMotion(MOTION_NUDGE, x, y, x + sx * dp(NUDGE_DP), y + sy * dp(NUDGE_DP), now,
                    NUDGE_OUT_MS + NUDGE_HOLD_MS + NUDGE_BACK_MS);
        }

        /** Puts the cursor on a point at once; a cursor that was not showing fades in there. */
        private void placeAt(long now, float x, float y) {
            if (!curOn) {
                curOn = true;
                curShownAt = now;
                curDim = 1f;
            }
            motion = MOTION_NONE;
            trailOn = false;
            curX = x;
            curY = y;
        }

        private void startMotion(int kind, float x0, float y0, float x1, float y1, long now, long dur) {
            motion = kind;
            mx0 = x0;
            my0 = y0;
            mx1 = x1;
            my1 = y1;
            mStart = now;
            mDur = dur;
            // A nudge returns to where it began; everything else rests at its end.
            curX = kind == MOTION_NUDGE ? x0 : x1;
            curY = kind == MOTION_NUDGE ? y0 : y1;
            trailOn = false;
            busyUntil = Math.max(busyUntil, now + dur);
            postInvalidateOnAnimation();
        }

        /** Sets posX / posY for this instant and retires a motion that has finished. */
        private void samplePosition(long now) {
            if (motion == MOTION_NONE) {
                posX = curX;
                posY = curY;
                return;
            }
            long el = now - mStart;
            if (el >= mDur) {
                motion = MOTION_NONE;
                trailOn = false;
                posX = curX;
                posY = curY;
                return;
            }
            float k;
            if (motion == MOTION_GLIDE) {
                k = glideEase(el / (float) mDur);
            } else if (motion == MOTION_DRAG) {
                // dispatchGesture moves along the path at a constant speed.
                k = clamp01(el / (float) mDur);
            } else if (el < NUDGE_OUT_MS) {
                k = easeOutCubic(el / (float) NUDGE_OUT_MS);
            } else if (el < NUDGE_OUT_MS + NUDGE_HOLD_MS) {
                k = 1f;
            } else {
                k = 1f - smooth((el - NUDGE_OUT_MS - NUDGE_HOLD_MS) / (float) NUDGE_BACK_MS);
            }
            posX = lerp(mx0, mx1, k);
            posY = lerp(my0, my1, k);
        }

        private void noteTarget(float x1, float y1, float x2, float y2) {
            tgtX1 = x1;
            tgtY1 = y1;
            tgtX2 = x2;
            tgtY2 = y2;
            targetPending = true;
        }

        // ------------------------------------------------------- geometry

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            geometryDirty = true;
            // A rotation or resize: the old position means nothing on the new screen.
            if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) clearCursor();
        }

        @Override
        public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            geometryDirty = true;
            return super.onApplyWindowInsets(insets);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            geometryDirty = true;
        }

        private void updateGeometry(int w, int h) {
            if (!geometryDirty && w == geoW && h == geoH) return;
            geometryDirty = false;
            labelDirty = true;
            edgeUniformsDirty = true;
            edgePathDirty = true;
            geoW = w;
            geoH = h;
            WindowInsets insets = getRootWindowInsets();

            boolean haveRadii = false;
            if (Build.VERSION.SDK_INT >= 31 && insets != null) {
                try {
                    haveRadii = Api31.readCornerRadii(insets, radii);
                } catch (Throwable ignored) {
                }
            }
            if (!haveRadii) {
                float fallback = resourceCornerRadius();
                for (int i = 0; i < 4; i++) radii[i] = fallback;
            }
            float maxR = Math.min(w, h) / 2f;
            float halo = dp(HALO_HI_DP);
            for (int i = 0; i < 4; i++) {
                radii[i] = Math.min(radii[i], maxR);
                radii8[i * 2] = radii[i];
                radii8[i * 2 + 1] = radii[i];
                // A square corner would put a crease in the halo where the two
                // edges' measurements meet; fan the measurement around it instead.
                pRadii[i] = Math.min(Math.max(radii[i], halo), maxR);
            }

            // Arc length along the outline, clockwise from the end of the top-left corner.
            float s = 0f;
            edgeStart[0] = s;
            s += w - pRadii[0] - pRadii[1];
            arcStart[0] = s;
            s += HALF_PI * pRadii[1];
            edgeStart[1] = s;
            s += h - pRadii[1] - pRadii[2];
            arcStart[1] = s;
            s += HALF_PI * pRadii[2];
            edgeStart[2] = s;
            s += w - pRadii[2] - pRadii[3];
            arcStart[2] = s;
            s += HALF_PI * pRadii[3];
            edgeStart[3] = s;
            s += h - pRadii[3] - pRadii[0];
            arcStart[3] = s;
            s += HALF_PI * pRadii[0];
            perimeter = Math.max(1f, s);
            headOrigin = w / 2f - pRadii[0];

            // The resource values stand in when this window is told about no
            // bars; a label a little higher than needed is the worst they can do.
            float top = dimenPx("status_bar_height");
            float bottom = dimenPx("navigation_bar_height");
            float ime = 0f;
            if (Build.VERSION.SDK_INT >= 30 && insets != null) {
                try {
                    Api30.readInsets(insets, insetScratch);
                    top = Math.max(insetScratch[0], top);
                    bottom = Math.max(insetScratch[1], bottom);
                    ime = insetScratch[2];
                } catch (Throwable ignored) {
                }
            }
            if (insets != null) {
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) top = Math.max(top, cutout.getSafeInsetTop());
            }
            insetTop = top;
            insetBottom = Math.max(bottom, ime);

            float rate = 60f;
            Display display = getDisplay();
            if (display != null && display.getRefreshRate() >= 30f) rate = display.getRefreshRate();
            int stride = Math.max(1, Math.round(rate / HOLD_FPS));
            // Aim half a refresh short of the target vsync so the frame lands on it.
            idleFrameDelayMs = stride <= 1 ? 0L : Math.max(1L, (long) ((stride - 0.5f) * 1000f / rate));
        }

        private float dimenPx(String name) {
            Resources res = getResources();
            int id = res.getIdentifier(name, "dimen", "android");
            if (id <= 0) return 0f;
            try {
                return res.getDimensionPixelSize(id);
            } catch (Resources.NotFoundException e) {
                return 0f;
            }
        }

        private float resourceCornerRadius() {
            float r = dimenPx("rounded_corner_radius");
            if (r <= 0f) r = dimenPx("rounded_corner_radius_top");
            return r > 0f ? r : dp(16f);
        }

        /**
         * Builds the label text and both of its resting places. Runs only when
         * the name or the geometry changed; measuring and ellipsizing allocate.
         */
        private void layoutLabel(int w, int h) {
            if (!labelDirty) return;
            labelDirty = false;
            float padL = dp(12f);
            float dot = dp(7f);
            float gap = dp(8f);
            float padR = dp(14f);
            float fixed = padL + dot + gap + padR;
            float templateW = labelPaint.measureText(service.getString(R.string.overlay_controlling, ""));
            float maxPill = Math.min(w - dp(48f), dp(300f));
            float maxText = Math.max(dp(40f), maxPill - fixed);
            float maxName = Math.max(dp(40f), maxText - templateW);
            // Prefer shrinking only the agent name; if the localized phrase itself is long,
            // clamp the final formatted label so the pill never overflows the screen.
            String name = TextUtils.ellipsize(shownOwner, labelPaint, maxName, TextUtils.TruncateAt.END).toString();
            String formatted = service.getString(R.string.overlay_controlling, name);
            labelText = TextUtils.ellipsize(formatted, labelPaint, maxText, TextUtils.TruncateAt.END).toString();
            float labelW = fixed + labelPaint.measureText(labelText);
            float labelH = dp(32f);
            float left = Math.max(dp(8f), (w - labelW) / 2f);
            float bottom = h - Math.max(insetBottom, dp(8f)) - dp(14f);
            labelBottomRect.set(left, bottom - labelH, left + labelW, bottom);
            float top = insetTop + dp(10f);
            labelTopRect.set(left, top, left + labelW, top + labelH);
        }

        /** Moves the label out of the way of the input that was just announced. */
        private void resolveLabelPosition(long now) {
            if (!targetPending) return;
            targetPending = false;
            int mode = LABEL_BOTTOM;
            float lift = 0f;
            if (pathNear(labelBottomRect, 0f)) {
                // Sit just above the highest point of the input, clear of it.
                float minY = Float.MAX_VALUE;
                for (int i = 0; i <= 4; i++) {
                    minY = Math.min(minY, lerp(tgtY1, tgtY2, i / 4f) - locOnScreen[1]);
                }
                lift = labelBottomRect.bottom - (minY - dp(LABEL_CLEAR_DP) - 1f);
                if (lift <= dp(LABEL_LIFT_MAX_DP) && !pathNear(labelBottomRect, lift)) {
                    mode = LABEL_LIFTED;
                } else if (!pathNear(labelTopRect, 0f)) {
                    mode = LABEL_TOP;
                    lift = 0f;
                } else {
                    return; // Nowhere is clear; stay put.
                }
            }
            if (mode == labelMode && Math.abs(lift - labelLift) < dp(2f)) return;
            if (labelMoveAt > 0L && !Float.isNaN(labelShownTop)) {
                // Interrupting a move: start from where the label is now.
                labelFromMode = LABEL_LIFTED;
                labelFromLift = labelBottomRect.top - labelShownTop;
            } else {
                labelFromMode = labelMode;
                labelFromLift = labelLift;
            }
            labelMode = mode;
            labelLift = lift;
            labelMoveAt = now;
        }

        /** The label's top edge when resting in the given place. */
        private float labelRestTop(int mode, float lift) {
            return mode == LABEL_TOP ? labelTopRect.top : labelBottomRect.top - lift;
        }

        /** Whether the input path passes near r moved up by lift pixels. */
        private boolean pathNear(RectF r, float lift) {
            float pad = dp(LABEL_CLEAR_DP);
            float top = r.top - lift;
            float bottom = r.bottom - lift;
            for (int i = 0; i <= 4; i++) {
                float k = i / 4f;
                float x = lerp(tgtX1, tgtX2, k) - locOnScreen[0];
                float y = lerp(tgtY1, tgtY2, k) - locOnScreen[1];
                if (x >= r.left - pad && x <= r.right + pad && y >= top - pad && y <= bottom + pad) {
                    return true;
                }
            }
            return false;
        }

        // ---------------------------------------------------------- frame

        @Override
        protected void onDraw(Canvas canvas) {
            if (!visible || suppressed) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            updateGeometry(w, h);
            layoutLabel(w, h);
            getLocationOnScreen(locOnScreen);

            long now = SystemClock.uptimeMillis();
            float dt = lastFrameAt == 0L ? 0.016f
                    : Math.min(0.1f, Math.max(0f, (now - lastFrameAt) / 1000f));
            lastFrameAt = now;
            resolveLabelPosition(now);

            boolean fadingOut = fadeOutAt > 0L;
            if (fadingOut) {
                presence = Math.max(0f, presence - dt * 1000f / FADE_OUT_MS);
                if (presence <= 0f) {
                    // Detach outside the draw traversal; no further frame is scheduled.
                    main.removeCallbacks(detachTask);
                    main.post(detachTask);
                    return;
                }
            } else {
                presence = Math.min(1f, presence + dt * 1000f / FADE_IN_MS);
            }
            float alpha = smooth(presence);

            boolean acting = inFlight || now < activeUntil;
            float target = acting ? 1f : 0f;
            float tau = target > energy ? ENERGY_RISE_SEC : ENERGY_FALL_SEC;
            energy += (target - energy) * (1f - (float) Math.exp(-dt / tau));
            if (!acting && energy < 0.01f) energy = 0f;

            float lap = ((now - shownAt) % SHIMMER_PERIOD_MS) / (float) SHIMMER_PERIOD_MS;
            float head = (headOrigin + lap * perimeter) % perimeter;

            drawEdge(canvas, w, h, alpha, head);
            boolean labelMoving = drawLabel(canvas, now, alpha);
            boolean cursorMoving = drawCursor(canvas, now, dt, alpha);

            if (fadingOut || presence < 1f || labelMoving || cursorMoving || idleFrameDelayMs <= 0L) {
                postInvalidateOnAnimation();
            } else {
                postInvalidateDelayed(idleFrameDelayMs);
            }
        }

        // ------------------------------------------------------ edge glow

        private void drawEdge(Canvas canvas, int w, int h, float alpha, float head) {
            if (alpha <= 0.001f) return;
            if (Build.VERSION.SDK_INT >= 33 && !edgeRuntimeFailed && canvas.isHardwareAccelerated()) {
                try {
                    if (edgeRuntime == null) {
                        edgeRuntime = Api33.create();
                        edgeUniformsDirty = true;
                    }
                    if (edgeUniformsDirty) {
                        edgeUniformsDirty = false;
                        Api33.setGeometry(edgeRuntime, w, h, radii, pRadii, edgeStart, arcStart,
                                perimeter, perimeter * SHIMMER_SPAN, density);
                    }
                    Api33.setFrame(edgeRuntime, head, alpha, energy);
                    edgePaint.setShader(edgeRuntime);
                    // Shade the four edge bands only; the glow ends inside them.
                    float maxR = Math.max(Math.max(radii[0], radii[1]), Math.max(radii[2], radii[3]));
                    float band = Math.min(Math.min(w, h) / 2f, maxR * 0.2929f + dp(HALO_HI_DP + 2f));
                    canvas.drawRect(0f, 0f, w, band, edgePaint);
                    canvas.drawRect(0f, h - band, w, h, edgePaint);
                    canvas.drawRect(0f, band, band, h - band, edgePaint);
                    canvas.drawRect(w - band, band, w, h - band, edgePaint);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "AgentOverlay edge shader unavailable, using canvas fallback: " + t.getMessage());
                    edgeRuntimeFailed = true;
                    edgeRuntime = null;
                    edgePaint.setShader(null);
                }
            }
            drawEdgeFallback(canvas, w, h, alpha, head);
        }

        /**
         * No shader: strokes centred on the display outline, so their outer
         * half falls off screen and the inner half reads as the line and its
         * halo. The highlight is the same travelling window, cut from the
         * outline in slices by arc length.
         */
        private void drawEdgeFallback(Canvas canvas, int w, int h, float alpha, float head) {
            if (edgePathDirty) {
                edgePathDirty = false;
                edgePath.rewind();
                edgePath.addRoundRect(0f, 0f, w, h, radii8, Path.Direction.CW);
                edgeMeasure.setPath(edgePath, true);
                edgePathLength = edgeMeasure.getLength();
            }
            float e = energy;
            float haloGain = lerp(HALO_ALPHA_HOLD, HALO_ALPHA_ACT, e) / HALO_ALPHA_HOLD;
            for (int i = 0; i < FALLBACK_HALO_DP.length; i++) {
                edgeStroke.setStrokeWidth(dp(FALLBACK_HALO_DP[i]) * 2f);
                edgeStroke.setColor(withAlpha(GLOW_BASE, FALLBACK_HALO_ALPHA[i] * haloGain * alpha));
                canvas.drawPath(edgePath, edgeStroke);
            }
            float coreBase = lerp(CORE_ALPHA_HOLD, CORE_ALPHA_ACT, e);
            edgeStroke.setStrokeWidth(dp(CORE_DP) * 2f);
            edgeStroke.setColor(withAlpha(GLOW_CORE, coreBase * alpha));
            canvas.drawPath(edgePath, edgeStroke);

            if (edgePathLength <= 1f) return;
            float span = edgePathLength * SHIMMER_SPAN;
            float slice = span / FALLBACK_SLICES;
            float headD = head / perimeter * edgePathLength;
            float coreLift = lerp(CORE_ALPHA_HI_HOLD, CORE_ALPHA_HI_ACT, e) - coreBase;
            for (int i = 0; i < FALLBACK_SLICES; i++) {
                float hl = highlightAt((i + 0.5f) / FALLBACK_SLICES);
                if (hl < 0.02f) continue;
                float from = headD - (i + 1) * slice;
                from -= (float) Math.floor(from / edgePathLength) * edgePathLength;
                segPath.rewind();
                float to = from + slice;
                if (to <= edgePathLength) {
                    edgeMeasure.getSegment(from, to, segPath, true);
                } else {
                    edgeMeasure.getSegment(from, edgePathLength, segPath, true);
                    edgeMeasure.getSegment(0f, to - edgePathLength, segPath, true);
                }
                edgeStroke.setStrokeWidth(dp(HALO_HI_DP) * 1.2f);
                edgeStroke.setColor(withAlpha(GLOW_HI, 0.30f * hl * alpha));
                canvas.drawPath(segPath, edgeStroke);
                edgeStroke.setStrokeWidth(dp(CORE_DP) * 2f);
                edgeStroke.setColor(withAlpha(GLOW_CORE_HI, coreLift * hl * alpha));
                canvas.drawPath(segPath, edgeStroke);
            }
        }

        // --------------------------------------------------- status label

        /** Returns whether the label is still animating. */
        private boolean drawLabel(Canvas canvas, long now, float masterAlpha) {
            if (labelText.isEmpty()) return false;
            float in = easeOutCubic((now - enterAt) / (float) LABEL_ENTER_MS);
            float a = masterAlpha * in;
            float slide = (1f - in) * dp(8f);
            boolean moving = in < 1f;
            float top = labelRestTop(labelMode, labelLift);
            if (labelMoveAt > 0L) {
                long el = now - labelMoveAt;
                float from = labelRestTop(labelFromMode, labelFromLift);
                if (Math.abs(top - from) <= dp(LABEL_LIFT_MAX_DP) + dp(4f)) {
                    // A short way: slide there.
                    if (el < LABEL_LIFT_MS) {
                        top = lerp(from, top, easeOutCubic(el / (float) LABEL_LIFT_MS));
                        moving = true;
                    } else {
                        labelMoveAt = 0L;
                    }
                } else if (el < LABEL_FLIP_OUT_MS) {
                    // Across the screen: fade out where it was...
                    top = from;
                    a *= 1f - el / (float) LABEL_FLIP_OUT_MS;
                    moving = true;
                } else if (el < LABEL_FLIP_OUT_MS + LABEL_FLIP_IN_MS) {
                    // ...and back in at the new place.
                    float k = easeOutCubic((el - LABEL_FLIP_OUT_MS) / (float) LABEL_FLIP_IN_MS);
                    a *= k;
                    slide = (1f - k) * dp(6f);
                    moving = true;
                } else {
                    labelMoveAt = 0L;
                }
            }
            labelShownTop = top;
            if (a <= 0.004f) return moving;

            RectF r = labelBottomRect;
            float dy = top < labelBottomRect.top - dp(LABEL_LIFT_MAX_DP) - dp(4f) ? -slide : slide;
            float l = r.left;
            float t = top + dy;
            float rr = r.right;
            float b = t + r.height();
            float cy = (t + b) / 2f;
            float radius = (b - t) / 2f;

            // A soft footing so the pill separates from dark content too.
            labelFill.setColor(withAlpha(0xFF000000, 0.16f * a));
            canvas.drawRoundRect(l, t + dp(1.5f), rr, b + dp(1.5f), radius, radius, labelFill);
            labelFill.setColor(withAlpha(LABEL_FILL, 0.88f * a));
            canvas.drawRoundRect(l, t, rr, b, radius, radius, labelFill);
            float half = labelRim.getStrokeWidth() / 2f;
            labelRim.setColor(withAlpha(0xFFFFFFFF, 0.16f * a));
            canvas.drawRoundRect(l + half, t + half, rr - half, b - half, radius - half, radius - half, labelRim);

            float dotR = dp(3.5f);
            float dotX = l + dp(12f) + dotR;
            if (energy > 0.01f) {
                dotPaint.setColor(withAlpha(LABEL_DOT, 0.28f * energy * a));
                canvas.drawCircle(dotX, cy, dotR + dp(2.5f) * energy, dotPaint);
            }
            dotPaint.setColor(withAlpha(LABEL_DOT, a));
            canvas.drawCircle(dotX, cy, dotR, dotPaint);

            labelPaint.setColor(withAlpha(LABEL_TEXT, 0.97f * a));
            canvas.drawText(labelText, l + dp(27f), cy + labelBaselineShift, labelPaint);
            return moving;
        }

        // --------------------------------------------------------- cursor

        /** Returns whether the cursor is still animating. */
        private boolean drawCursor(Canvas canvas, long now, float dt, float masterAlpha) {
            if (!curOn) return false;
            samplePosition(now);
            float x = posX - locOnScreen[0];
            float y = posY - locOnScreen[1];

            // Press: down quickly, held for the contact, back up when it ends.
            float scale = 1f;
            float contact = 0f;
            boolean pressing = pressAt > 0L;
            if (pressing) {
                if (now >= releaseAt + PRESS_UP_MS) {
                    pressAt = 0L;
                    pressing = false;
                } else if (now >= releaseAt) {
                    float t = (now - releaseAt) / (float) PRESS_UP_MS;
                    scale = lerp(PRESS_SCALE, 1f, easeOutBack(t));
                    contact = 1f - easeOutCubic(t);
                } else {
                    float k = easeOutCubic((now - pressAt) / (float) PRESS_DOWN_MS);
                    scale = lerp(1f, PRESS_SCALE, k);
                    contact = k;
                }
            }

            // Full strength while it works, dimmer once it has been still for a while.
            boolean idle = motion == MOTION_NONE && !pressing && now - busyUntil > IDLE_DIM_AFTER_MS;
            float dimTarget = idle ? IDLE_DIM_ALPHA : 1f;
            float tau = dimTarget > curDim ? 0.05f : 0.14f;
            curDim += (dimTarget - curDim) * (1f - (float) Math.exp(-dt / tau));
            boolean dimming = Math.abs(dimTarget - curDim) > 0.01f;
            if (!dimming) curDim = dimTarget;

            float fadeIn = clamp01((now - curShownAt) / (float) CURSOR_FADE_MS);
            float a = masterAlpha * fadeIn * curDim;

            // The click burst, under the pointer. It follows the tip while the contact is
            // down (a swipe drags it along) and is left behind to spread out on release.
            boolean bursting = false;
            if (burstOn) {
                float r;
                float ba;
                if (now < burstRelease) {
                    burstX = posX;
                    burstY = posY;
                    float k = easeOutCubic((now - burstStart) / (float) BURST_GROW_MS);
                    r = dp(BURST_HOLD_DP) * lerp(0.35f, 1f, k);
                    ba = BURST_HOLD_ALPHA * clamp01(k * 1.6f);
                    bursting = true;
                } else {
                    float t = (now - burstRelease) / (float) BURST_OUT_MS;
                    if (t >= 1f) {
                        burstOn = false;
                        r = 0f;
                        ba = 0f;
                    } else {
                        // A tap released before the grow finished spreads from where it got to.
                        float grown = easeOutCubic(Math.min(1f,
                                (burstRelease - burstStart) / (float) BURST_GROW_MS));
                        float r0 = dp(BURST_HOLD_DP) * lerp(0.35f, 1f, grown);
                        r = lerp(r0, burstMax, easeOutCubic(t));
                        float fade = 1f - t;
                        ba = BURST_HOLD_ALPHA * Math.max(grown, 0.6f) * fade * fade;
                        bursting = true;
                    }
                }
                float bAlpha = ba * masterAlpha * fadeIn;
                if (r > 0.5f && bAlpha > 0.004f) {
                    int bs = canvas.save();
                    canvas.translate(burstX - locOnScreen[0], burstY - locOnScreen[1]);
                    float s = r / burstMax;
                    canvas.scale(s, s);
                    burstPaint.setAlpha(Math.round(255f * bAlpha));
                    canvas.drawCircle(0f, 0f, burstMax, burstPaint);
                    canvas.restoreToCount(bs);
                }
            }

            if (a > 0.004f) {
                int saved = canvas.save();
                canvas.translate(x, y);
                if (trailOn && motion == MOTION_DRAG) {
                    // The stretch covered in the last TRAIL_MS, fading toward its tail.
                    float len = (float) Math.hypot(mx1 - mx0, my1 - my0)
                            * Math.min(now - mStart, TRAIL_MS) / mDur;
                    if (len > 1f) {
                        int trail = canvas.save();
                        canvas.rotate(trailAngleDeg);
                        canvas.scale(len, 1f);
                        trailPaint.setAlpha(Math.round(255f * a));
                        canvas.drawRect(-1f, -dp(1.75f), 0f, dp(1.75f), trailPaint);
                        canvas.restoreToCount(trail);
                    }
                }
                // The pointer lights up while it is pressed.
                cursorFill.setColor(lerpColor(CURSOR_FILL, CURSOR_FILL_PRESSED, contact));
                canvas.scale(scale, scale);
                if (a < 0.995f) {
                    // One layer, so the outline does not show through the fill when dimmed.
                    canvas.saveLayerAlpha(-dp(4f), -dp(4f), cursorExtent, cursorExtent, Math.round(255f * a));
                }
                canvas.drawPath(cursorPath, cursorInk);
                canvas.drawPath(cursorPath, cursorOutline);
                canvas.drawPath(cursorPath, cursorFill);
                canvas.restoreToCount(saved);
            }
            return motion != MOTION_NONE || pressing || bursting || fadeIn < 1f || dimming;
        }
    }
}
