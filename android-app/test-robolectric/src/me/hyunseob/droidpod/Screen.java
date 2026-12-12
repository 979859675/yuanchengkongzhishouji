package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.Robolectric;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.util.ReflectionHelpers;

/**
 * Drives MainActivity the way a user does (taps a label, types into a field)
 * and writes what it shows into a transcript.
 *
 * The activity is created but not resumed: resuming starts its once-a-second
 * refresh. A test asks for a refresh itself, after it has changed the state.
 */
final class Screen {
    final MainActivity activity;
    final Transcript log;
    private ShadowActivity.PermissionsRequest lastPermissionRequest;
    private String shown;

    private Screen(MainActivity activity, Transcript log) {
        this.activity = activity;
        this.log = log;
    }

    static Screen launch(Transcript log) {
        return launch(log, null);
    }

    static Screen launch(Transcript log, Intent intent) {
        log.step(intent == null ? "open the app" : "open the app with " + Transcript.describe(intent));
        MainActivity a = (intent == null
                ? Robolectric.buildActivity(MainActivity.class)
                : Robolectric.buildActivity(MainActivity.class, intent)).create().get();
        Screen s = new Screen(a, log);
        s.effects();
        return s;
    }

    /** Runs the pass the activity runs every second while it is on screen. */
    Screen refresh() {
        ReflectionHelpers.callInstanceMethod(activity, "updateUi");
        effects();
        return this;
    }

    /** Writes the whole screen under a heading. */
    Screen showAll(String title) {
        shown = dump();
        log.title(title);
        log.text(shown);
        return this;
    }

    /**
     * Writes what changed on the screen since it was last written: removed
     * lines with "-", new lines with "+", and the line above each change so it
     * can be placed. The first call writes the whole screen.
     */
    Screen show(String title) {
        if (shown == null) return showAll(title);
        String now = dump();
        log.title(title + " (changes)");
        log.text(LineDiff.of(shown, now));
        shown = now;
        return this;
    }

    private String dump() {
        // The version is the only text on the screen that changes with a release.
        return ScreenDump.of(activity).replace("DroidPod v" + version(), "DroidPod v<version>");
    }

    /** Says what the test changes outside the app, in the transcript. */
    Screen note(String what) {
        log.step(what);
        return this;
    }

    /** Changes the bridge state the way the service would, then lets the screen catch up. */
    Screen state(String what, BridgeState.Edit edit) {
        log.step("state: " + what);
        BridgeState.update(edit);
        return refresh();
    }

    /** What Android reports for the four things the setup screen checks, then a refresh. */
    Screen allow(boolean notifications, boolean accessibility, boolean listener, boolean battery) {
        log.step("android: notifications " + (notifications ? "allowed" : "denied")
                + ", accessibility service " + (accessibility ? "on" : "off")
                + ", notification access " + (listener ? "on" : "off")
                + ", battery " + (battery ? "unrestricted" : "optimized"));
        TestApp.allow(notifications, accessibility, listener, battery);
        return refresh();
    }

    /** Moves the device clock forward, then refreshes. */
    Screen advance(long seconds) {
        log.step("time: " + seconds + " seconds later");
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(seconds));
        return refresh();
    }

    /** Records what the app did after something outside it changed (the server answered, a call came back). */
    Screen then(String what) {
        log.step(what);
        effects();
        return this;
    }

    Screen tap(String label) {
        return tap(label, 0);
    }

    /** Taps the nth visible view with this text or description, counting from 0. */
    Screen tap(String label, int nth) {
        List<View> found = find(label);
        if (found.size() <= nth) {
            throw new AssertionError("no visible view " + (nth + 1) + " labelled \"" + label + "\" on:\n" + ScreenDump.of(activity));
        }
        View v = found.get(nth);
        if (!v.isEnabled()) throw new AssertionError("\"" + label + "\" is disabled");
        log.step("tap \"" + label + "\"" + (found.size() > 1 ? " (" + (nth + 1) + " of " + found.size() + ")" : ""));
        // A switch toggles and tells its change listener, yet reports false for want of a click listener.
        boolean handled = v.performClick();
        if (!handled && !(v instanceof android.widget.Checkable)) {
            throw new AssertionError("\"" + label + "\" does nothing when tapped");
        }
        effects();
        return this;
    }

    /** Whether a view with this label is on screen and can be tapped now. */
    boolean canTap(String label) {
        List<View> found = find(label);
        return !found.isEmpty() && found.get(0).isEnabled();
    }

    /** Replaces the text of the nth visible field, counting from 0. */
    Screen type(int nth, String value) {
        List<EditText> fields = new ArrayList<>();
        for (View v : all()) {
            if (v instanceof EditText) fields.add((EditText) v);
        }
        if (fields.size() <= nth) throw new AssertionError("no visible field " + (nth + 1) + " on:\n" + ScreenDump.of(activity));
        EditText e = fields.get(nth);
        CharSequence hint = e.getHint();
        log.step("type \"" + value + "\" into field " + (nth + 1)
                + (hint != null && hint.length() > 0 ? " (\"" + hint + "\")" : ""));
        e.setText(value);
        effects();
        return this;
    }

    /** The system back gesture or button. */
    Screen back() {
        log.step("go back");
        activity.onBackPressed();
        effects();
        if (activity.isFinishing()) log.text("  the app closes");
        return this;
    }

    /** A second intent for the activity that is already open. */
    Screen newIntent(Intent intent) {
        log.step("the app is opened again with " + Transcript.describe(intent));
        ReflectionHelpers.callInstanceMethod(activity, "onNewIntent",
                ReflectionHelpers.ClassParameter.from(Intent.class, intent));
        effects();
        return this;
    }

    /** Presses the open dialog's confirming button. */
    Screen confirmDialog() {
        AlertDialog d = log.dialog();
        if (d == null || !d.isShowing()) throw new AssertionError("no dialog is open");
        log.step("confirm the dialog (\"" + d.getButton(AlertDialog.BUTTON_POSITIVE).getText() + "\")");
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        effects();
        return this;
    }

    /** Presses the open dialog's other button. */
    Screen dismissDialog() {
        AlertDialog d = log.dialog();
        if (d == null || !d.isShowing()) throw new AssertionError("no dialog is open");
        log.step("dismiss the dialog (\"" + d.getButton(AlertDialog.BUTTON_NEGATIVE).getText() + "\")");
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        effects();
        return this;
    }

    Screen effects() {
        log.effects();
        ShadowActivity.PermissionsRequest r = shadowOf(activity).getLastRequestedPermission();
        if (r != null && r != lastPermissionRequest) {
            log.text("  asks for permission: " + String.join(", ", r.requestedPermissions));
            lastPermissionRequest = r;
        }
        return this;
    }

    private String version() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private List<View> find(String label) {
        List<View> out = new ArrayList<>();
        for (View v : all()) {
            boolean byText = v instanceof TextView && !(v instanceof EditText) && label.contentEquals(((TextView) v).getText());
            boolean byDescription = v.getContentDescription() != null && label.contentEquals(v.getContentDescription());
            if ((byText || byDescription) && tapTarget(v) != null) out.add(tapTarget(v));
        }
        return out;
    }

    /** The view itself, or the row around it that takes the tap (a setup step's header). */
    private static View tapTarget(View v) {
        if (v.hasOnClickListeners() || v instanceof android.widget.Checkable) return v;
        if (v.getParent() instanceof View && ((View) v.getParent()).hasOnClickListeners()) return (View) v.getParent();
        return null;
    }

    /** Every visible view, in screen order. */
    private List<View> all() {
        List<View> out = new ArrayList<>();
        collect(activity.findViewById(android.R.id.content), out);
        return out;
    }

    private static void collect(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }
}
