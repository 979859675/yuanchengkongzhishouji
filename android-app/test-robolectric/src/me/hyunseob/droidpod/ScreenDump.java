package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.Checkable;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import org.robolectric.util.ReflectionHelpers;

/**
 * Writes what a screen shows as text, one line per view that is visible, so a
 * test can compare a whole screen with one that was recorded earlier.
 *
 * A line holds what the user can tell apart and what the code sets: the kind
 * of view, its text, colours and text size, its padding, whether it can be
 * tapped, whether it is switched on. Nothing is laid out in these tests, so
 * measured sizes and positions are left out.
 */
final class ScreenDump {
    private ScreenDump() {}

    /** The activity's content, from the view the activity set. */
    static String of(Activity activity) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < content.getChildCount(); i++) append(out, content.getChildAt(i), 0);
        return out.toString();
    }

    static String of(View view) {
        StringBuilder out = new StringBuilder();
        append(out, view, 0);
        return out.toString();
    }

    /** Whether the view and everything it sits in is visible. */
    static boolean shown(View v) {
        while (true) {
            if (v.getVisibility() != View.VISIBLE) return false;
            if (!(v.getParent() instanceof View)) return true;
            v = (View) v.getParent();
        }
    }

    private static void append(StringBuilder out, View v, int depth) {
        // A hidden view takes everything inside it off the screen.
        if (v.getVisibility() != View.VISIBLE) return;
        for (int i = 0; i < depth; i++) out.append("  ");
        out.append(kind(v));

        if (v instanceof TextView) {
            TextView t = (TextView) v;
            out.append(' ').append(quote(t.getText()));
            if (v instanceof EditText && t.getHint() != null) out.append(" hint=").append(quote(t.getHint()));
            out.append(" color=").append(hex(t.getCurrentTextColor()));
            out.append(" size=").append(number(t.getTextSize()));
        }
        if (v instanceof Checkable) out.append(((Checkable) v).isChecked() ? " on" : " off");
        if (v.getContentDescription() != null) out.append(" desc=").append(quote(v.getContentDescription()));
        // MainActivity marks a button, a tab or a segment as the highlighted one with a Boolean tag.
        if (v.getTag() instanceof Boolean) out.append((Boolean) v.getTag() ? " highlighted" : " plain");
        background(out, v.getBackground());
        if (v instanceof ProgressBar) {
            ColorStateList tint = ((ProgressBar) v).getIndeterminateTintList();
            if (tint != null) out.append(" tint=").append(hex(tint.getDefaultColor()));
        }
        if (v.getPaddingLeft() != 0 || v.getPaddingTop() != 0 || v.getPaddingRight() != 0 || v.getPaddingBottom() != 0) {
            out.append(" pad=").append(v.getPaddingLeft()).append(',').append(v.getPaddingTop())
                    .append(',').append(v.getPaddingRight()).append(',').append(v.getPaddingBottom());
        }
        if (v.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            int top = ((LinearLayout.LayoutParams) v.getLayoutParams()).topMargin;
            if (top != 0) out.append(" top=").append(top);
        }
        if (!v.isEnabled()) out.append(" disabled");
        if (v.getAlpha() != 1f) out.append(" alpha=").append(number(v.getAlpha()));
        if (v.hasOnClickListeners()) out.append(" tappable");
        out.append('\n');

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) append(out, g.getChildAt(i), depth + 1);
        }
    }

    private static String kind(View v) {
        if (v instanceof EditText) return "Field";
        if (v instanceof Button && !(v instanceof Checkable)) return "Button";
        if (v instanceof ProgressBar) return "Spinner";
        if (v instanceof ImageView) return "Image";
        // The framework's own class, not a subclass of it in the app.
        Class<?> c = v.getClass();
        while (c.getSimpleName().isEmpty() || !c.getName().startsWith("android.")) c = c.getSuperclass();
        if (c == TextView.class) return "Text";
        return c.getSimpleName();
    }

    /** The colour a background is filled with and outlined in, when it is one shape. */
    private static void background(StringBuilder out, Drawable d) {
        // A button's ripple: the first layer is the button's own background.
        if (d instanceof LayerDrawable && ((LayerDrawable) d).getNumberOfLayers() > 0) {
            d = ((LayerDrawable) d).getDrawable(0);
        }
        if (d instanceof ColorDrawable) {
            out.append(" bg=").append(hex(((ColorDrawable) d).getColor()));
        } else if (d instanceof GradientDrawable) {
            ColorStateList fill = ((GradientDrawable) d).getColor();
            if (fill != null) out.append(" bg=").append(hex(fill.getDefaultColor()));
            out.append(stroke((GradientDrawable) d));
        }
    }

    /** GradientDrawable has no getter for its outline; the tests run on one Android version, so its field is read. */
    private static String stroke(GradientDrawable d) {
        try {
            Object state = ReflectionHelpers.getField(d, "mGradientState");
            int width = ReflectionHelpers.getField(state, "mStrokeWidth");
            ColorStateList colors = ReflectionHelpers.getField(state, "mStrokeColors");
            if (width <= 0 || colors == null) return "";
            return " stroke=" + hex(colors.getDefaultColor()) + "/" + width;
        } catch (RuntimeException e) {
            return " stroke=?";
        }
    }

    private static String hex(int color) {
        return String.format("#%08X", color);
    }

    /** 13 for 13.0, 0.4 for 0.4. */
    private static String number(float f) {
        return f == Math.rint(f) ? String.valueOf((long) f) : String.valueOf(f);
    }

    static String quote(CharSequence s) {
        return '"' + String.valueOf(s).replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"") + '"';
    }
}
