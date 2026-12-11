package me.hyunseob.droidpod;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Tells whether a piece of text on screen belongs to a notification of an app
 * covered by Sensitive App Guard. The notification shade, the lock screen and
 * heads-up banners are drawn by the system UI, so the window's package says
 * nothing about whose text a row holds; the text itself is all there is to go
 * by. Plain Java, so it runs in the JVM tests.
 */
final class GuardText {
    private GuardText() {
    }

    /** Shorter pieces are matched only when they are the whole of a field. */
    static final int MIN_PART = 6;

    /** Lower-cased, with every run of whitespace turned into one space. */
    static String normalize(CharSequence s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = b.length() > 0;
                continue;
            }
            if (space) b.append(' ');
            space = false;
            b.append(c);
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * Adds one field of a protected notification to the set of texts to hide:
     * the field as a whole, and each of its lines, since the shade can show a
     * long text one line at a time.
     */
    static void add(Set<String> into, CharSequence field) {
        String whole = normalize(field);
        if (whole.codePointCount(0, whole.length()) < 2) return;
        into.add(whole);
        if (field == null) return;
        for (String line : field.toString().split("[\\r\\n]+")) {
            String l = normalize(line);
            if (l.codePointCount(0, l.length()) >= MIN_PART) into.add(l);
        }
    }

    /**
     * True when shown is, holds, or is a piece of one of the hidden texts.
     * Equal texts always match; a part counts from {@link #MIN_PART}
     * characters, so that a short title cannot blank every label that happens
     * to contain it.
     */
    static boolean matches(CharSequence shown, Collection<String> hidden) {
        if (hidden == null || hidden.isEmpty()) return false;
        String s = normalize(shown);
        int len = s.codePointCount(0, s.length());
        if (len < 2) return false;
        if (hidden.contains(s)) return true;
        for (String h : hidden) {
            int hl = h.codePointCount(0, h.length());
            if (hl >= MIN_PART && s.contains(h)) return true;
            if (len >= MIN_PART && h.contains(s)) return true;
        }
        return false;
    }

    /** An unmodifiable copy, or the shared empty set. */
    static Set<String> freeze(Set<String> texts) {
        return texts.isEmpty() ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new HashSet<>(texts));
    }

    /**
     * True when a node carrying the name of a protected app is big enough to
     * be a preview of that app (a card on the recents screen, a home-screen
     * widget) rather than an icon with its label.
     */
    static boolean isPreviewSized(long nodeArea, long screenArea) {
        return screenArea > 0 && nodeArea * 8 >= screenArea;
    }
}
