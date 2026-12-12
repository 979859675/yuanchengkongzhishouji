package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayList;
import java.util.List;

/** One view as another app would report it to the accessibility service; a test builds a screen out of these. */
final class Node {
    final AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
    private final List<Node> kids = new ArrayList<>();

    /** A visible, enabled view of the app pkg with the given class and bounds on screen. */
    static Node of(String pkg, String cls, int left, int top, int right, int bottom) {
        Node n = new Node();
        n.info.setPackageName(pkg);
        n.info.setClassName(cls);
        n.info.setBoundsInScreen(new Rect(left, top, right, bottom));
        n.info.setVisibleToUser(true);
        n.info.setEnabled(true);
        return n;
    }

    Node text(String s) {
        info.setText(s);
        return this;
    }

    Node desc(String s) {
        info.setContentDescription(s);
        return this;
    }

    Node hint(String s) {
        info.setHintText(s);
        return this;
    }

    /** The view shows its hint in place of text, as an empty field does. */
    Node showingHint() {
        info.setShowingHintText(true);
        return this;
    }

    Node id(String resourceName) {
        info.setViewIdResourceName(resourceName);
        return this;
    }

    Node click() {
        info.setClickable(true);
        return this;
    }

    Node longClick() {
        info.setLongClickable(true);
        return this;
    }

    Node edit() {
        info.setEditable(true);
        return this;
    }

    Node scroll() {
        info.setScrollable(true);
        return this;
    }

    Node check(boolean checked) {
        info.setCheckable(true);
        info.setChecked(checked);
        return this;
    }

    Node focus() {
        info.setFocused(true);
        return this;
    }

    Node select() {
        info.setSelected(true);
        return this;
    }

    Node disable() {
        info.setEnabled(false);
        return this;
    }

    Node password() {
        info.setPassword(true);
        return this;
    }

    Node inputType(int type) {
        info.setInputType(type);
        return this;
    }

    Node invisible() {
        info.setVisibleToUser(false);
        return this;
    }

    Node add(Node... children) {
        for (Node k : children) {
            kids.add(k);
            shadowOf(info).addChild(k.info);
        }
        return this;
    }

    /** Puts this view and everything under it into a window. */
    void into(AccessibilityWindowInfo window) {
        shadowOf(info).setAccessibilityWindowInfo(window);
        for (Node k : kids) k.into(window);
    }
}
