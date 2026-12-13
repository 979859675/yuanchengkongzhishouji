package me.hyunseob.droidpod;

/**
 * What one of tsfunnel's events does to the app's state. An event is a line
 * tsfunnel marked with this launch's event tag (events.go); the marker has
 * to open the line. contract/events.txt lists every event tsfunnel prints.
 *
 * Nothing here touches Android: the service applies the change, shows the
 * status and refreshes the alert.
 */
final class TsEvents {
    private TsEvents() {
    }

    /** What the service has to do after the state has changed. */
    static final class Outcome {
        /** The status to show, or null to leave the status as it is. */
        final String status;
        /** Whether the conditions behind the alert notification may have changed. */
        final boolean refreshAlert;

        private Outcome(String status, boolean refreshAlert) {
            this.status = status;
            this.refreshAlert = refreshAlert;
        }
    }

    private static final Outcome NOTHING = new Outcome(null, false);

    private static Outcome status(String status) {
        return new Outcome(status, false);
    }

    private static Outcome statusAndAlert(String status) {
        return new Outcome(status, true);
    }

    /**
     * Applies one event to the state being edited.
     *
     * @param tailnetOnly whether the app is in Tailnet Only mode
     * @param elapsedNow the device's elapsed-time clock, in milliseconds
     */
    static Outcome apply(BridgeState.Editor bs, String event, boolean tailnetOnly, long elapsedNow) {
        return apply(bs, event, tailnetOnly, elapsedNow, UiStrings.english());
    }

    static Outcome apply(BridgeState.Editor bs, String event, boolean tailnetOnly, long elapsedNow, UiStrings s) {
        UiStrings text = s != null ? s : UiStrings.english();
        String v;
        if ((v = marker(event, "FUNNEL_HELP_URL=")) != null) {
            bs.funnelHelpUrl = SafeUrls.tailscaleOrEmpty(v);
            return NOTHING;
        }
        if ((v = marker(event, "FUNNEL_ERROR=")) != null) {
            bs.setupError = v;
            return status(text.get(UiStrings.Key.STATUS_FUNNEL_NOT_ENABLED));
        }
        if ((v = marker(event, "TAILNET_ERROR=")) != null) {
            bs.setupError = v;
            return status(text.get(UiStrings.Key.STATUS_TAILNET_HTTPS_NOT_ENABLED));
        }
        if (event.equals("FUNNEL_LISTENING") || event.equals("TAILNET_LISTENING")) {
            bs.setupError = "";
            bs.funnelHelpUrl = "";
            return NOTHING;
        }
        if ((v = marker(event, "MCP_URL=")) != null) {
            bs.mcpUrl = v;
            bs.authUrl = "";
            return status(text.get(tailnetOnly
                    ? UiStrings.Key.STATUS_JOINED_TAILNET_ONLY
                    : UiStrings.Key.STATUS_JOINED_FUNNEL));
        }
        if (marker(event, "CERT_PROVISIONING=") != null) {
            bs.certProvisioning = true;
            if (bs.certProvisioningSince == 0L) bs.certProvisioningSince = elapsedNow;
            return status(text.get(UiStrings.Key.STATUS_CERT_PROVISIONING));
        }
        if ((v = marker(event, "CERT_ERROR=")) != null) {
            return status(text.get(UiStrings.Key.STATUS_CERT_RETRYING, v));
        }
        if (marker(event, "CERT_READY=") != null) {
            bs.certProvisioning = false;
            bs.certProvisioningSince = 0L;
            return NOTHING;
        }
        if (event.startsWith("READY Funnel listening")) {
            listening(bs);
            return statusAndAlert(text.get(UiStrings.Key.STATUS_SERVING_FUNNEL));
        }
        if (event.startsWith("READY Tailnet-only listening")) {
            listening(bs);
            return statusAndAlert(text.get(UiStrings.Key.STATUS_SERVING_TAILNET));
        }
        if ((v = marker(event, "TS_NEEDS_LOGIN=")) != null) {
            bs.funnelReady = false;
            bs.tsOnline = false;
            bs.authUrl = SafeUrls.tailscaleOrEmpty(v);
            return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_NEEDS_LOGIN));
        }
        if ((v = marker(event, "TS_OFFLINE=")) != null) {
            boolean keyExpired = "key_expired".equals(v);
            boolean needsLogin = "needs_login".equals(v);
            bs.tsOnline = false;
            if (keyExpired) bs.tsKeyExpired = true;
            if (keyExpired || needsLogin) bs.funnelReady = false;
            if (keyExpired) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_KEY_EXPIRED));
            if (needsLogin) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_LOGIN_REQUIRED));
            if (bs.funnelReady) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_RECONNECTING));
            return statusAndAlert(null);
        }
        if (event.equals("TS_ONLINE")) {
            bs.tsOnline = true;
            bs.tsKeyExpired = false;
            bs.authUrl = "";
            if (bs.mcpUrl.isEmpty()) return statusAndAlert(null);
            bs.funnelReady = true;
            return statusAndAlert(text.get(tailnetOnly
                    ? UiStrings.Key.STATUS_SERVING_TAILNET
                    : UiStrings.Key.STATUS_SERVING_FUNNEL));
        }
        if ((v = marker(event, "TS_LOGIN_URL=")) != null) {
            // The sign-in link tsnet prints while the node is logged out.
            String link = SafeUrls.tailscaleOrEmpty(v);
            if (link.isEmpty() || bs.funnelReady) return NOTHING;
            bs.authUrl = link;
            return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_SIGN_IN_BRING_ONLINE));
        }
        return NOTHING;
    }

    private static void listening(BridgeState.Editor bs) {
        bs.funnelReady = true;
        bs.tsOnline = true;
        bs.tsKeyExpired = false;
        bs.authUrl = "";
    }

    /** The value of an event that opens with key, or null for any other event. */
    private static String marker(String event, String key) {
        return event.startsWith(key) ? event.substring(key.length()).trim() : null;
    }
}
