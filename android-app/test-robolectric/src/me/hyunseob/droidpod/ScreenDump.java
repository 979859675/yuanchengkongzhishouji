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
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Writes what a screen shows as text, one line per view that is visible, so a
 * test can compare a whole screen with one that was recorded earlier.
 *
 * A line holds what the user can tell apart: the kind of view, its text, its
 * colours, whether it can be pressed, whether it is switched on. Sizes and
 * positions are left out: nothing is laid out in these tests.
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
        }
        if (v instanceof Checkable) out.append(((Checkable) v).isChecked() ? " on" : " off");
        if (v.getContentDescription() != null) out.append(" desc=").append(quote(v.getContentDescription()));
        // MainActivity marks a button, a tab or a segment as the highlighted one with a Boolean tag.
        if (v.getTag() instanceof Boolean) out.append((Boolean) v.getTag() ? " highlighted" : " plain");
        String fill = fill(v.getBackground());
        if (fill != null) out.append(" bg=").append(fill);
        if (v instanceof ProgressBar) {
            ColorStateList tint = ((ProgressBar) v).getIndeterminateTintList();
            if (tint != null) out.append(" tint=").append(hex(tint.getDefaultColor()));
        }
        if (!v.isEnabled()) out.append(" disabled");
        if (v.getAlpha() != 1f) out.append(" alpha=").append(v.getAlpha());
        if (v.hasOnClickListeners()) out.append(" tappable");
        out.append('\n');

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) append(out, g.getChildAt(i), depth + 1);
        }
    }

    private static String kind(View v) {
        // The framework's own class, not an anonymous subclass of it.
        Class<?> c = v.getClass();
        while (c.getSimpleName().isEmpty() || !c.getName().startsWith("android.")) c = c.getSuperclass();
        if (v instanceof EditText) return "Field";
        if (v instanceof Button && !(v instanceof Checkable)) return "Button";
        if (v instanceof ProgressBar) return "Spinner";
        if (v instanceof ImageView) return "Image";
        if (c == TextView.class) return "Text";
        return c.getSimpleName();
    }

    /** The colour a background is filled with, when it has one colour. */
    private static String fill(Drawable d) {
        if (d instanceof ColorDrawable) return hex(((ColorDrawable) d).getColor());
        if (d instanceof GradientDrawable) {
            ColorStateList c = ((GradientDrawable) d).getColor();
            return c == null ? null : hex(c.getDefaultColor());
        }
        // A button's ripple: the first layer is the button's own background.
        if (d instanceof LayerDrawable && ((LayerDrawable) d).getNumberOfLayers() > 0) {
            return fill(((LayerDrawable) d).getDrawable(0));
        }
        return null;
    }

    private static String hex(int color) {
        return String.format("#%08X", color);
    }

    private static String quote(CharSequence s) {
        return '"' + String.valueOf(s).replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"") + '"';
    }
}
