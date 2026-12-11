package me.hyunseob.droidpod;

import java.util.Locale;

/**
 * Checks on the Tailscale settings that can arrive from outside the app, as
 * extras on the intent that opens it (the way adb provisions a device).
 * MainActivity is the launcher activity, so any app on the phone can send
 * that intent: the values are cleaned here and applied only after the user
 * confirms them on screen.
 */
final class SetupExtras {
    static final int MAX_HOSTNAME = 63;
    static final int MAX_AUTH_KEY = 512;

    private SetupExtras() {
    }

    /** A DNS label made of what the input holds, or an empty string. */
    static String cleanHostname(String raw) {
        if (raw == null) return "";
        String host = raw.trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9-]", "");
        if (host.length() > MAX_HOSTNAME) host = host.substring(0, MAX_HOSTNAME);
        return host.replaceAll("^-+|-+$", "");
    }

    /** Whether key has the shape of a Tailscale key: "tskey-" and printable ASCII, nothing else. */
    static boolean isAuthKey(String key) {
        if (key == null || key.length() > MAX_AUTH_KEY || !key.startsWith("tskey-") || key.length() < 12) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return false;
        }
        return true;
    }
}
