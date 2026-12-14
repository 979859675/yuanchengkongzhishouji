package me.hyunseob.droidpod;

import java.util.List;

/** The rules the service follows without asking Android anything: events, the alert, status issues. */
final class RulesTest {
    private static final long NOW = 1_765_500_000L;

    static void run() {
        events();
        alerts();
        issues();
        BridgeState.update(bs -> reset(bs));
    }

    private static void reset(BridgeState.Editor bs) {
        bs.funnelReady = false;
        bs.mcpUrl = "";
        bs.authUrl = "";
        bs.setupError = "";
        bs.funnelHelpUrl = "";
        bs.certProvisioning = false;
        bs.certProvisioningSince = 0L;
        bs.tsOnline = true;
        bs.tsKeyExpired = false;
        bs.tsKeyExpiryAt = 0L;
        bs.tsKeyExpiringSoon = false;
        bs.recentBackgroundKillNotice = "";
    }

    /** Applies one event to a state prepared by setup, and hands back what the service is told to do. */
    private static TsEvents.Outcome apply(BridgeState.Edit setup, String event, boolean tailnetOnly) {
        TsEvents.Outcome[] out = new TsEvents.Outcome[1];
        BridgeState.update(bs -> {
            reset(bs);
            setup.apply(bs);
            out[0] = TsEvents.apply(bs, event, tailnetOnly, 5000L);
        });
        return out[0];
    }

    private static void events() {
        TsEvents.Outcome o = apply(bs -> bs.authUrl = "https://login.tailscale.com/a/1", "MCP_URL= https://p.ts.net/mcp ", false);
        Check.eq("https://p.ts.net/mcp", BridgeState.get().mcpUrl, "MCP_URL keeps the trimmed link");
        Check.eq("", BridgeState.get().authUrl, "and drops the sign-in link");
        Check.eq("Joined the tailnet. Opening Funnel…", o.status, "with the Funnel status");
        Check.that(!o.refreshAlert, "and no alert refresh");
        o = apply(bs -> { }, "MCP_URL=https://p.ts.net/mcp", true);
        Check.eq("Joined the tailnet. Starting the Tailnet-only listener…", o.status, "MCP_URL in Tailnet Only mode");

        o = apply(bs -> { }, "CERT_PROVISIONING=p.ts.net", false);
        Check.that(BridgeState.get().certProvisioning, "CERT_PROVISIONING marks the certificate as on its way");
        Check.eq(5000L, BridgeState.get().certProvisioningSince, "from the time of the first such event");
        o = apply(bs -> bs.certProvisioningSince = 1000L, "CERT_PROVISIONING=p.ts.net", false);
        Check.eq(1000L, BridgeState.get().certProvisioningSince, "a second one keeps the first time");

        o = apply(bs -> bs.funnelReady = true, "TS_OFFLINE=status_error", false);
        Check.that(BridgeState.get().funnelReady && !BridgeState.get().tsOnline, "a passing outage keeps the listener ready");
        Check.eq("Tailscale connection interrupted. Reconnecting…", o.status, "and says it is reconnecting");
        o = apply(bs -> { }, "TS_OFFLINE=status_error", false);
        Check.eq(null, o.status, "an outage before the listener is up leaves the status");
        Check.that(o.refreshAlert, "but still refreshes the alert");
        o = apply(bs -> bs.funnelReady = true, "TS_OFFLINE=key_expired", false);
        Check.that(BridgeState.get().tsKeyExpired && !BridgeState.get().funnelReady, "an expired key takes the listener down");
        Check.eq("Tailscale key expired. Sign in again to reconnect.", o.status, "and says so");

        o = apply(bs -> bs.tsOnline = false, "TS_ONLINE", false);
        Check.that(BridgeState.get().tsOnline && !BridgeState.get().funnelReady, "TS_ONLINE without a link is not ready yet");
        Check.eq(null, o.status, "and leaves the status");
        o = apply(bs -> bs.mcpUrl = "https://p.ts.net/mcp", "TS_ONLINE", true);
        Check.that(BridgeState.get().funnelReady, "TS_ONLINE with a link is ready");
        Check.eq("Serving MCP on your Tailnet only.", o.status, "with the mode's status");

        o = apply(bs -> { }, "TS_LOGIN_URL=https://evil.example.com/a/1", false);
        Check.eq("", BridgeState.get().authUrl, "a sign-in link outside Tailscale is dropped");
        Check.that(o.status == null && !o.refreshAlert, "and changes nothing");
        o = apply(bs -> bs.funnelReady = true, "TS_LOGIN_URL=https://login.tailscale.com/a/1", false);
        Check.eq("", BridgeState.get().authUrl, "a sign-in link while live is ignored");
        o = apply(bs -> { }, "TS_LOGIN_URL=https://login.tailscale.com/a/1", false);
        Check.eq("https://login.tailscale.com/a/1", BridgeState.get().authUrl, "a sign-in link while not live is kept");
        Check.that(o.refreshAlert, "and refreshes the alert");

        o = apply(bs -> bs.setupError = "x", "noise MCP_URL=https://p.ts.net/mcp", false);
        Check.eq("", BridgeState.get().mcpUrl, "a marker that does not open the line is no event");
        Check.eq("x", BridgeState.get().setupError, "and leaves the state alone");
        Check.that(o.status == null && !o.refreshAlert, "and asks for nothing");
    }

    private static Alerts.Alert pick(BridgeState.Edit setup, boolean setupDone, boolean batteryOk) {
        return Alerts.pick(BridgeState.update(bs -> {
            reset(bs);
            setup.apply(bs);
        }), setupDone, batteryOk, NOW);
    }

    private static void alerts() {
        Check.eq(null, pick(bs -> { }, false, false), "nothing to say before setup is done");
        Check.eq("battery_opt", pick(bs -> { }, true, false).key, "battery optimization after setup");
        Check.eq(null, pick(bs -> { }, true, true), "nothing to say when all is well");
        Check.eq(null, pick(bs -> bs.authUrl = "https://login.tailscale.com/a/1", false, true),
                "a sign-in link before setup is done is the setup screen's business");
        Check.eq("needs_login:https://login.tailscale.com/a/1",
                pick(bs -> bs.authUrl = "https://login.tailscale.com/a/1", true, false).key, "sign-in outranks battery");
        Check.eq("battery_opt", pick(bs -> {
            bs.authUrl = "https://login.tailscale.com/a/1";
            bs.funnelReady = true;
        }, true, false).key, "a stale sign-in link while live does not count");
        Check.eq("key_expired", pick(bs -> {
            bs.tsKeyExpired = true;
            bs.authUrl = "https://login.tailscale.com/a/1";
            bs.recentBackgroundKillNotice = "stopped";
        }, true, false).key, "an expired key outranks everything");
        Alerts.Alert soon = pick(bs -> {
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 2 * 86400L - 60L;
            bs.recentBackgroundKillNotice = "stopped";
        }, true, true);
        Check.eq("key_expiring:2", soon.key, "a key about to expire outranks the stop notice");
        Check.eq("Expires in 2 days. Disable key expiry in the Tailscale admin console.", soon.body, "and counts the days");
        Check.eq("Expires within 24 hours. Disable key expiry in the Tailscale admin console.", pick(bs -> {
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3600L;
        }, true, true).body, "the last day reads as hours");
        Check.eq(null, pick(bs -> bs.tsKeyExpiringSoon = true, true, true), "expiring soon without a date says nothing");
        Check.eq("bg_kill:stopped", pick(bs -> bs.recentBackgroundKillNotice = "stopped", true, true).key, "the stop notice comes last");

        Check.eq(-1, Alerts.daysUntilKeyExpiry(0L, NOW), "no expiry date");
        Check.eq(0, Alerts.daysUntilKeyExpiry(NOW, NOW), "expiring this second");
        Check.eq(1, Alerts.daysUntilKeyExpiry(NOW + 1L, NOW), "any part of a day counts as one");
        Check.eq(1, Alerts.daysUntilKeyExpiry(NOW + 86400L, NOW), "exactly one day");
        Check.eq(2, Alerts.daysUntilKeyExpiry(NOW + 86401L, NOW), "one second over a day");
    }

    private static String codes(List<StatusIssues.Issue> issues) {
        StringBuilder sb = new StringBuilder();
        for (StatusIssues.Issue i : issues) sb.append(sb.length() > 0 ? "," : "").append(i.code);
        return sb.toString();
    }

    private static void issues() {
        BridgeState ok = BridgeState.update(bs -> reset(bs));
        Check.eq("", codes(StatusIssues.collect(ok, true, true, true, true, NOW)), "nothing to report when all is well");
        Check.eq("accessibility_disabled,notification_listener_disabled,battery_optimization_active,post_notifications_denied",
                codes(StatusIssues.collect(ok, false, false, false, false, NOW)), "the four checks, in order");
        List<StatusIssues.Issue> disconnected = StatusIssues.collect(ok, true, false, true, false,
                true, true, NOW);
        Check.eq("accessibility_service_unavailable,notification_listener_unavailable", codes(disconnected),
                "enabled permissions with disconnected services are reported separately");
        Check.that(disconnected.get(0).userAction.contains("Wait briefly"),
                "the accessibility issue advises waiting instead of re-authorizing");
        Check.that(disconnected.get(1).userAction.contains("do not toggle the permission"),
                "the notification issue does not tell the user to re-authorize");
        BridgeState bad = BridgeState.update(bs -> {
            bs.tsKeyExpired = true;
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 60L;
            bs.recentBackgroundKillNotice = "stopped";
            bs.setupError = "funnel off";
        });
        List<StatusIssues.Issue> got = StatusIssues.collect(bad, true, true, true, true, NOW);
        Check.eq("tailscale_key_expired,background_kill_detected,tailscale_setup_incomplete", codes(got),
                "an expired key is not also reported as expiring");
        Check.eq("stopped", got.get(1).userAction, "the stop notice is passed on as written");
        Check.eq("Finish Tailscale setup in the DroidPod app: funnel off", got.get(2).userAction, "the setup error is quoted");
        BridgeState soon = BridgeState.update(bs -> {
            reset(bs);
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3 * 86400L;
        });
        got = StatusIssues.collect(soon, true, true, true, true, NOW);
        Check.eq("tailscale_key_expiring_soon", codes(got), "a key about to expire");
        Check.eq("Tailscale node key expires in 3 day(s). Disable key expiry for this device in the Tailscale admin console.",
                got.get(0).userAction, "with the days left");
    }
}
