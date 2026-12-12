package me.hyunseob.droidpod;


import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * What BridgeService makes of each line tsfunnel prints: the state it
 * keeps, the text of its ongoing notification, and the alert it raises.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeEventsTest {
    private static final String BASE = "https://pixel.tail1234.ts.net";
    private static final String LOGIN = "https://login.tailscale.com/a/1a2b3c4d5e";

    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    @Test
    public void firstStartInFunnelMode() {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("first start, Public Funnel");
        b.says("MODE=funnel");
        b.says("CONTROL_LISTENING=127.0.0.1:18788");
        b.says("TS_LOGIN_URL=https://evil.example.com/a/1a2b3c4d5e");
        b.says("TS_LOGIN_URL=" + LOGIN);
        b.says("TS_LOGIN_URL=" + LOGIN);
        b.says("TS_NEEDS_LOGIN=" + LOGIN);
        b.says("TS_ONLINE");
        b.says("PUBLIC_BASE=" + BASE);
        b.says("MCP_URL=" + BASE + "/mcp");
        b.says("CERT_PROVISIONING=pixel.tail1234.ts.net");
        log.step("5 seconds pass");
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        b.says("CERT_PROVISIONING=pixel.tail1234.ts.net");
        b.says("CERT_ERROR=acme: too many requests");
        b.says("CERT_ERROR=acme: too many requests");
        b.says("CERT_READY=pixel.tail1234.ts.net");
        b.says("FUNNEL_LISTENING");
        b.says("READY Funnel listening on " + BASE + "/mcp");
        b.says("READY Funnel listening on " + BASE + "/mcp");
        Golden.check("events-funnel-first-start", log.text());
    }

    @Test
    public void funnelNotEnabledYet() {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("the tailnet does not allow Funnel yet");
        b.says("MCP_URL=" + BASE + "/mcp");
        b.says("FUNNEL_ERROR=Funnel is not enabled for this tailnet");
        b.says("FUNNEL_HELP_URL=https://login.tailscale.com/f/funnel?node=nABCDEF");
        b.says("FUNNEL_HELP_URL=https://example.com/f/funnel");
        b.says("FUNNEL_HELP_URL=http://login.tailscale.com/f/funnel");
        b.says("FUNNEL_HELP_URL=https://login.tailscale.com/f/funnel?node=nABCDEF");
        b.says("FUNNEL_ERROR=Funnel is not enabled for this tailnet");
        b.says("FUNNEL_LISTENING");
        b.says("READY Funnel listening on " + BASE + "/mcp");
        Golden.check("events-funnel-not-enabled", log.text());
    }

    @Test
    public void tailnetOnlyMode() {
        TestApp.prefs().edit().putString(BridgeService.KEY_NETWORK_MODE, BridgeService.MODE_TAILNET).commit();
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("Tailnet Only");
        b.says("MODE=tailnet");
        b.says("MCP_URL=" + BASE + "/mcp");
        b.says("TAILNET_ERROR=MagicDNS is off");
        b.says("TAILNET_LISTENING");
        b.says("READY Tailnet-only listening on " + BASE + "/mcp");
        b.says("TS_OFFLINE=status_error");
        b.says("TS_ONLINE");
        b.says("FUNNEL_DISABLED");
        Golden.check("events-tailnet", log.text());
    }

    @Test
    public void connectionLostAndBack() {
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).commit();
        TestApp.allow(true, true, true, true);
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("set up and live, then the connection comes and goes");
        b.says("MCP_URL=" + BASE + "/mcp");
        b.says("READY Funnel listening on " + BASE + "/mcp");

        b.says("TS_OFFLINE=status_error");
        b.says("TS_OFFLINE=status_error");
        b.says("TS_OFFLINE=no_derp");
        b.says("TS_ONLINE");
        b.says("TS_ONLINE");

        b.says("TS_LOGIN_URL=" + LOGIN);
        b.says("TS_OFFLINE=needs_login");
        b.says("TS_LOGIN_URL=" + LOGIN);
        b.says("TS_ONLINE");

        b.says("TS_NEEDS_LOGIN=" + LOGIN);
        b.says("TS_NEEDS_LOGIN=javascript:alert(1)");
        b.says("TS_NEEDS_LOGIN=");
        b.says("TS_ONLINE");

        b.says("TS_OFFLINE=key_expired");
        b.says("TS_OFFLINE=status_error");
        b.says("TS_NEEDS_LOGIN=" + LOGIN);
        b.says("TS_ONLINE");

        log.title("lines the app does nothing with");
        b.says("TS_WATCHDOG_RESTART=offline_too_long");
        b.says("FUNNEL_DISABLED");
        b.says("PUBLIC_BASE=" + BASE);
        b.says("hello");
        b.says("");
        b.says("READY");
        b.says("ts_online");
        b.says(" TS_OFFLINE=key_expired");
        Golden.check("events-connection", log.text());
    }

    @Test
    public void offlineBeforeTheFirstListener() {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("not set up yet: offline and sign-in events before anything listens");
        b.says("TS_OFFLINE=status_error");
        b.says("TS_OFFLINE=needs_login");
        b.says("TS_NEEDS_LOGIN=" + LOGIN);
        b.says("TS_OFFLINE=key_expired");
        b.says("TS_ONLINE");
        Golden.check("events-before-setup", log.text());
    }

    @Test
    public void statusWhilePaused() {
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, true).commit();
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("paused: the ongoing notification says so, whatever the status is");
        b.says("MCP_URL=" + BASE + "/mcp");
        b.says("READY Funnel listening on " + BASE + "/mcp");
        b.says("TS_OFFLINE=status_error");
        log.step("the user resumes; the next status shows again");
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, false).commit();
        log.effects();
        b.says("TS_ONLINE");
        Golden.check("events-paused", log.text());
    }

    @Test
    public void alerts() {
        Transcript log = new Transcript();
        long now = System.currentTimeMillis() / 1000L;
        log.title("the alert notification, one condition at a time");

        alert(log, "nothing wrong, setup not finished, battery optimization on", () -> { });
        alert(log, "a sign-in link, setup not finished", () -> BridgeState.update(e -> e.authUrl = LOGIN));
        alert(log, "Android stopped the app, setup not finished", () -> BridgeState.update(e -> {
            e.authUrl = "";
            e.recentBackgroundKillNotice = "Android stopped DroidPod in the background 2 hours ago.";
        }));
        alert(log, "the same again", () -> { });
        alert(log, "the notice is dismissed", () -> BridgeService.dismissBackgroundKillNotice(TestApp.app()));

        alert(log, "setup finished, battery optimization still on",
                () -> TestApp.prefs().edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).commit());
        alert(log, "a sign-in link while not live", () -> BridgeState.update(e -> e.authUrl = LOGIN));
        alert(log, "another sign-in link", () -> BridgeState.update(e -> e.authUrl = LOGIN + "x"));
        alert(log, "live, the link still stored", () -> BridgeState.update(e -> e.funnelReady = true));
        alert(log, "battery optimization off", () -> TestApp.allow(false, false, false, true));
        alert(log, "the key expires in under three days", () -> BridgeState.update(e -> {
            e.tsKeyExpiringSoon = true;
            e.tsKeyExpiryAt = now + 3 * 86400L - 3600L;
        }));
        alert(log, "the key expires in under two days", () -> BridgeState.update(e -> e.tsKeyExpiryAt = now + 2 * 86400L - 3600L));
        alert(log, "the key expires in an hour", () -> BridgeState.update(e -> e.tsKeyExpiryAt = now + 3600L));
        alert(log, "the key expired a minute ago, not yet reported as expired",
                () -> BridgeState.update(e -> e.tsKeyExpiryAt = now - 60L));
        alert(log, "expiring soon without a date", () -> BridgeState.update(e -> e.tsKeyExpiryAt = 0L));
        alert(log, "Android stopped the app", () -> BridgeState.update(e ->
                e.recentBackgroundKillNotice = "Android stopped DroidPod in the background 2 hours ago."));
        alert(log, "the key expired; everything else still true", () -> BridgeState.update(e -> {
            e.tsKeyExpired = true;
            e.tsKeyExpiryAt = now - 60L;
            e.funnelReady = false;
        }));
        alert(log, "the key is fine again", () -> BridgeState.update(e -> {
            e.tsKeyExpired = false;
            e.tsKeyExpiringSoon = false;
            e.tsKeyExpiryAt = 0L;
            e.authUrl = "";
            e.funnelReady = true;
        }));
        alert(log, "the notice is dismissed", () -> BridgeService.dismissBackgroundKillNotice(TestApp.app()));
        Golden.check("alerts", log.text());
    }

    private static void alert(Transcript log, String what, Runnable change) {
        log.step(what);
        change.run();
        BridgeService.refreshAlertNotification(TestApp.app());
        log.effects();
    }
}
