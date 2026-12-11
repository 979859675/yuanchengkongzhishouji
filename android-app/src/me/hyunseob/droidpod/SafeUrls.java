package me.hyunseob.droidpod;

import java.net.URI;
import java.util.Locale;

/**
 * Checks on the links the app opens in a browser on the user's behalf. They
 * come from tsfunnel, which gets them from Tailscale; the check makes sure
 * nothing else can ever be opened by the sign-in and help buttons.
 */
final class SafeUrls {
    private SafeUrls() {
    }

    /** An https link on tailscale.com or one of its subdomains, with no user info or port. */
    static boolean isTailscale(String url) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') return false;
        }
        try {
            URI u = new URI(url);
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            if (u.getRawUserInfo() != null || u.getPort() != -1) return false;
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("tailscale.com") || host.endsWith(".tailscale.com");
        } catch (Exception e) {
            return false;
        }
    }

    /** The link, or an empty string when it is not one the app may open. */
    static String tailscaleOrEmpty(String url) {
        return isTailscale(url) ? url : "";
    }
}
