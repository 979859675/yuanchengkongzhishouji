package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.List;

/**
 * What phone_status lists under issues: each permission, service connection,
 * or setup check that needs attention. Nothing here touches Android; the
 * service reads the grants and connection flags and passes them in.
 */
final class StatusIssues {
    private StatusIssues() {
    }

    static final class Issue {
        final String code;
        final String userAction;

        private Issue(String code, String userAction) {
            this.code = code;
            this.userAction = userAction;
        }
    }

    /** @param nowSeconds the wall clock, in seconds since the epoch */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            long nowSeconds) {
        return collect(st, accessibilityEnabled, accessibilityEnabled, notifListenerEnabled,
                notifListenerEnabled, batteryOptIgnored, postNotifsGranted, nowSeconds);
    }

    /**
     * Reports the persisted Android grants separately from whether their
     * services are currently connected to this process.
     */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            boolean accessibilityConnected,
            boolean notifListenerEnabled,
            boolean notifListenerConnected,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            long nowSeconds) {
        List<Issue> issues = new ArrayList<>();
        if (!accessibilityEnabled) {
            issues.add(new Issue("accessibility_disabled",
                    "Enable DroidPod under Settings > Accessibility (on Android 13+, first open App info > menu > Allow restricted settings)."));
        } else if (!accessibilityConnected) {
            issues.add(new Issue("accessibility_service_unavailable",
                    "Android still grants DroidPod's accessibility service, but it is not connected. Wait briefly for Android to reconnect it; check battery/background restrictions before changing the permission."));
        }
        if (!notifListenerEnabled) {
            issues.add(new Issue("notification_listener_disabled",
                    "Enable Notification access for DroidPod under Settings > Notifications > Notification access."));
        } else if (!notifListenerConnected) {
            issues.add(new Issue("notification_listener_unavailable",
                    "Android still grants notification access, but the listener is not connected. Wait briefly for Android to reconnect it; do not toggle the permission unless Settings shows it is off."));
        }
        if (!batteryOptIgnored) {
            issues.add(new Issue("battery_optimization_active",
                    "Set DroidPod battery usage to Unrestricted under Settings > Apps > DroidPod > Battery so Android does not stop it in the background."));
        }
        if (st.tsKeyExpired) {
            issues.add(new Issue("tailscale_key_expired",
                    "The Tailscale node key expired. Open DroidPod to sign in again and disable key expiry in the Tailscale admin console."));
        } else if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, nowSeconds);
            issues.add(new Issue("tailscale_key_expiring_soon",
                    "Tailscale node key expires in " + days + " day(s). Disable key expiry for this device in the Tailscale admin console."));
        }
        if (!st.recentBackgroundKillNotice.isEmpty()) {
            issues.add(new Issue("background_kill_detected", st.recentBackgroundKillNotice));
        }
        if (!postNotifsGranted) {
            issues.add(new Issue("post_notifications_denied",
                    "Allow notifications for DroidPod under Settings > Apps > DroidPod > Notifications so the foreground service status stays visible."));
        }
        if (!st.setupError.isEmpty()) {
            issues.add(new Issue("tailscale_setup_incomplete",
                    "Finish Tailscale setup in the DroidPod app: " + st.setupError));
        }
        return issues;
    }
}
