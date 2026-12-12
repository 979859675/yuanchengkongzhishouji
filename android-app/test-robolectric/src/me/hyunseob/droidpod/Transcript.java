package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowToast;

/**
 * The record a test builds and compares with the recorded file: what the
 * test did, line by line, and after each step everything the app did that
 * can be seen from outside it: state and preference changes, notifications,
 * screens and services it started, toasts, dialogs, the clipboard, and what
 * it sent to tsfunnel.
 */
final class Transcript {
    private final StringBuilder out = new StringBuilder();
    private final FakeTsfunnel tsfunnel;
    private BridgeState state = BridgeState.get();
    private Map<String, String> prefs = prefs();
    private String status = statusNotification();
    private String alert = alertNotification();
    private AlertDialog dialog;
    private String clip = clip();

    Transcript() {
        this(null);
    }

    Transcript(FakeTsfunnel tsfunnel) {
        this.tsfunnel = tsfunnel;
        ShadowToast.reset();
    }

    /** A heading for the next part. */
    Transcript title(String title) {
        out.append("== ").append(title).append('\n');
        return this;
    }

    /** What the test does next. */
    Transcript step(String what) {
        out.append("> ").append(what).append('\n');
        return this;
    }

    Transcript text(String block) {
        out.append(block);
        if (!block.endsWith("\n")) out.append('\n');
        return this;
    }

    /** Appends everything the app did since the last call. */
    Transcript effects() {
        TestApp.settle();

        BridgeState now = BridgeState.get();
        String changed = StateDump.changes(state, now);
        if (!changed.isEmpty()) out.append(indent("state ", changed));
        state = now;

        Map<String, String> p = prefs();
        TreeSet<String> keys = new TreeSet<>(prefs.keySet());
        keys.addAll(p.keySet());
        for (String k : keys) {
            String was = prefs.get(k);
            String is = p.get(k);
            if (was == null ? is != null : !was.equals(is)) {
                out.append("  pref ").append(k).append(": ").append(was).append(" -> ").append(is).append('\n');
            }
        }
        prefs = p;

        String s = statusNotification();
        if (s == null ? status != null : !s.equals(status)) out.append("  status notification: ").append(s).append('\n');
        status = s;
        String a = alertNotification();
        if (a == null ? alert != null : !a.equals(alert)) out.append("  alert notification: ").append(a).append('\n');
        alert = a;

        Intent i;
        while ((i = shadowOf(TestApp.app()).getNextStartedActivity()) != null) {
            out.append("  opens: ").append(describe(i)).append('\n');
        }
        while ((i = shadowOf(TestApp.app()).getNextStartedService()) != null) {
            out.append("  starts service: ").append(describe(i)).append('\n');
        }

        int toasts = ShadowToast.shownToastCount();
        if (toasts > 0) {
            out.append("  toast: ").append(ScreenDump.quote(ShadowToast.getTextOfLatestToast()));
            if (toasts > 1) out.append(" (the last of ").append(toasts).append(")");
            out.append('\n');
            ShadowToast.reset();
        }

        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        if (d != null && d != dialog && d.isShowing()) {
            out.append("  dialog: ").append(ScreenDump.quote(shadowOf(d).getTitle()))
                    .append(" / ").append(ScreenDump.quote(shadowOf(d).getMessage()))
                    .append(" [").append(button(d, DialogInterface.BUTTON_NEGATIVE)).append(" | ")
                    .append(button(d, DialogInterface.BUTTON_POSITIVE)).append("]\n");
            dialog = d;
        }

        String c = clip();
        if (c == null ? clip != null : !c.equals(clip)) out.append("  clipboard: ").append(c).append('\n');
        clip = c;

        if (tsfunnel != null) out.append(tsfunnel.takeRequests());
        return this;
    }

    /** Starts again from the app as it is now, after a test put it back to a fresh install. */
    Transcript rebase() {
        TestApp.settle();
        state = BridgeState.get();
        prefs = prefs();
        status = statusNotification();
        alert = alertNotification();
        clip = clip();
        while (shadowOf(TestApp.app()).getNextStartedActivity() != null) { }
        while (shadowOf(TestApp.app()).getNextStartedService() != null) { }
        ShadowToast.reset();
        if (tsfunnel != null) tsfunnel.takeRequests();
        return this;
    }

    /** The dialog that is open, for a test to answer. */
    AlertDialog dialog() {
        return dialog;
    }

    String text() {
        return out.toString();
    }

    private static String button(AlertDialog d, int which) {
        Button b = d.getButton(which);
        return b == null ? "-" : String.valueOf(b.getText());
    }

    private static String indent(String label, String lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines.split("\n")) sb.append("  ").append(label).append(line.trim()).append('\n');
        return sb.toString();
    }

    private static Map<String, String> prefs() {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, ?> e : TestApp.prefs().getAll().entrySet()) {
            out.put(e.getKey(), String.valueOf(e.getValue()));
        }
        return out;
    }

    private static String statusNotification() {
        NotificationManager nm = (NotificationManager) TestApp.app().getSystemService(Context.NOTIFICATION_SERVICE);
        Notification n = shadowOf(nm).getNotification(1);
        return n == null ? null : ScreenDump.quote(n.extras.getCharSequence(Notification.EXTRA_TEXT));
    }

    private static String alertNotification() {
        NotificationManager nm = (NotificationManager) TestApp.app().getSystemService(Context.NOTIFICATION_SERVICE);
        Notification n = shadowOf(nm).getNotification(2);
        return n == null ? null : ScreenDump.quote(n.extras.getCharSequence(Notification.EXTRA_TITLE))
                + " / " + ScreenDump.quote(n.extras.getCharSequence(Notification.EXTRA_TEXT));
    }

    private static String clip() {
        ClipboardManager cm = (ClipboardManager) TestApp.app().getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData data = cm.getPrimaryClip();
        if (data == null || data.getItemCount() == 0) return null;
        boolean sensitive = data.getDescription().getExtras() != null
                && data.getDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
        return ScreenDump.quote(data.getDescription().getLabel()) + " = " + ScreenDump.quote(data.getItemAt(0).getText())
                + (sensitive ? " (marked sensitive)" : "");
    }

    /** An intent without what differs from run to run: its action or target, its data and its extras. */
    static String describe(Intent i) {
        StringBuilder sb = new StringBuilder();
        if (i.getComponent() != null) sb.append(i.getComponent().getShortClassName());
        if (i.getAction() != null) sb.append(sb.length() > 0 ? " " : "").append(i.getAction());
        if (i.getData() != null) sb.append(' ').append(i.getData());
        if (i.getType() != null) sb.append(" type=").append(i.getType());
        Bundle extras = i.getExtras();
        if (extras != null) {
            for (String k : new TreeSet<>(extras.keySet())) {
                Object v = extras.get(k);
                sb.append(' ').append(k).append('=');
                if (v instanceof Intent) sb.append('{').append(describe((Intent) v)).append('}');
                else if (v instanceof CharSequence) sb.append(ScreenDump.quote((CharSequence) v));
                else if (v instanceof Object[]) sb.append(java.util.Arrays.toString((Object[]) v));
                else sb.append(v);
            }
        }
        return sb.toString();
    }
}
