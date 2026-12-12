package me.hyunseob.droidpod;

/**
 * Which condition, if any, is worth a heads-up notification: one that can
 * cut DroidPod off while the app is not open on screen. The most pressing
 * one wins. Nothing here touches Android; the service posts the result.
 */
final class Alerts {
    private Alerts() {
    }

    static final class Alert {
        /** Names the condition and its detail: the same key means the same alert is already showing. */
        final String key;
        final String title;
        final String body;

        private Alert(String key, String title, String body) {
            this.key = key;
            this.title = title;
            this.body = body;
        }
    }

    /**
     * @param setupDone whether the user has finished setup once
     * @param batteryOk whether DroidPod is exempt from battery optimization
     * @param nowSeconds the wall clock, in seconds since the epoch
     * @return the alert to show, or null when nothing needs one
     */
    static Alert pick(BridgeState st, boolean setupDone, boolean batteryOk, long nowSeconds) {
        if (st.tsKeyExpired) {
            return new Alert("key_expired", "Tailscale key expired",
                    "Sign in again and disable key expiry in the Tailscale admin console.");
        }
        if (setupDone && !st.funnelReady && !st.authUrl.isEmpty()) {
            return new Alert("needs_login:" + st.authUrl, "Tailscale sign-in required",
                    "Open DroidPod to reconnect this phone to your tailnet.");
        }
        if (setupDone && !batteryOk) {
            return new Alert("battery_opt", "Battery optimization is on",
                    "Set DroidPod battery usage to Unrestricted so Android does not stop it.");
        }
        if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = daysUntilKeyExpiry(st.tsKeyExpiryAt, nowSeconds);
            return new Alert("key_expiring:" + days, "Tailscale key expires soon",
                    (days <= 1 ? "Expires within 24 hours." : "Expires in " + days + " days.")
                            + " Disable key expiry in the Tailscale admin console.");
        }
        if (!st.recentBackgroundKillNotice.isEmpty()) {
            return new Alert("bg_kill:" + st.recentBackgroundKillNotice, "DroidPod was stopped by Android",
                    st.recentBackgroundKillNotice);
        }
        return null;
    }

    /**
     * Whole days remaining before the Tailscale node key expires, or -1 if expiry is disabled.
     *
     * @param expiryAt when the key expires, in seconds since the epoch; 0 or less when it does not
     */
    static int daysUntilKeyExpiry(long expiryAt, long nowSeconds) {
        if (expiryAt <= 0L) return -1;
        long remainSec = expiryAt - nowSeconds;
        if (remainSec <= 0L) return 0;
        return (int) Math.max(1L, (remainSec + 86399L) / 86400L);
    }
}
