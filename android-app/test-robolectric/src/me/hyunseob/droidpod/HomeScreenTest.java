package me.hyunseob.droidpod;

import android.os.SystemClock;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The Home tab once setup is done: every connection state, the warnings, the clients and the buttons. */
@RunWith(RobolectricTestRunner.class)
public class HomeScreenTest {
    private static final String MCP = "https://droidpod.tail1234.ts.net/mcp";
    private static final String STATUS_NO_CLIENTS = "{\"paused\":false,\"client_count\":0,\"clients\":[]}";

    @Before
    public void installedAndSetUp() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
    }

    private static void live() {
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = MCP;
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
            e.clientCount = 0;
        });
    }

    @Test
    public void connectionStates() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.showAll("the service has just started");

        s.state("joined the tailnet", e -> {
            e.mcpUrl = MCP;
            e.lastStatus = "Joined the tailnet. Opening Funnel…";
        }).show("starting the listener");
        s.state("a certificate is being issued", e -> {
            e.certProvisioning = true;
            e.certProvisioningSince = SystemClock.elapsedRealtime();
            e.lastStatus = "Getting a Let's Encrypt certificate… The first time can take a minute.";
        }).show("issuing the certificate");
        s.advance(30).show("30 seconds in");
        s.advance(45).show("75 seconds in");
        s.state("the listener is up; the client count is not known yet", e -> {
            e.certProvisioning = false;
            e.certProvisioningSince = 0L;
            e.funnelReady = true;
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
        }).show("live, checking clients");
        s.state("no clients", e -> e.clientCount = 0).show("live, nobody paired");
        s.state("one client, only its name known", e -> {
            e.clientCount = 1;
            e.clientNames = "Claude";
        }).show("live, one client");
        s.state("three clients, only names known", e -> {
            e.clientCount = 3;
            e.clientNames = "Claude, ChatGPT, Cursor";
        }).show("live, three clients");
        s.state("Tailscale drops", e -> e.tsOnline = false).show("reconnecting");
        s.state("Tailscale is back", e -> e.tsOnline = true).show("live again");

        s.note("preference: network mode is Tailnet Only");
        TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET).commit();
        s.refresh().show("live in Tailnet Only");

        s.state("signed out", e -> {
            e.funnelReady = false;
            e.tsOnline = false;
            e.authUrl = "https://login.tailscale.com/a/1a2b3c4d";
            e.lastStatus = "Tailscale sign-in required. Open DroidPod to reconnect.";
        }).show("sign-in required");
        s.tap("Sign In");
        s.state("the node key expired", e -> e.tsKeyExpired = true).show("key expired");
        s.state("a sign-in link that is not on tailscale.com", e -> e.authUrl = "http://login.tailscale.com/a/1");
        s.tap("Sign In");

        s.state("signed in, but HTTPS is off for the tailnet", e -> {
            e.authUrl = "";
            e.tsKeyExpired = false;
            e.tsOnline = true;
            e.setupError = "MagicDNS and HTTPS certificates are not enabled.";
            e.lastStatus = "MagicDNS and HTTPS certificates are not enabled for this tailnet yet.";
        }).show("HTTPS setup required (Tailnet Only)");
        s.tap("Configure");
        s.note("preference: network mode is Public Funnel");
        TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_FUNNEL).commit();
        s.state("Funnel is off for the tailnet", e -> {
            e.setupError = "Funnel is not enabled for this tailnet.";
            e.funnelHelpUrl = "https://login.tailscale.com/f/funnel?node=n1234";
            e.lastStatus = "Funnel is not enabled for this tailnet yet.";
        }).show("Funnel setup required");
        s.tap("Configure");

        Golden.check("screen-home-connection", log.text());
    }

    @Test
    public void pauseAndResume() throws Exception {
        live();
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel().status(STATUS_NO_CLIENTS)
                .answer("/control/pause", 200, "{\"ok\":true}")) {
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.showAll("live");
            s.tap("Pause").show("paused");
            s.state("signed out while paused", e -> {
                e.funnelReady = false;
                e.authUrl = "https://login.tailscale.com/a/1a2b3c4d";
            }).show("sign-in comes before the pause notice");
            s.state("signed in again, the certificate is being renewed", e -> {
                e.authUrl = "";
                e.certProvisioning = true;
                e.certProvisioningSince = SystemClock.elapsedRealtime();
            }).show("issuing a certificate while paused");
            s.state("still connecting", e -> {
                e.certProvisioning = false;
                e.certProvisioningSince = 0L;
                e.mcpUrl = "";
                e.lastStatus = "Starting…";
            }).show("connecting while paused");
            s.state("live again", e -> {
                e.funnelReady = true;
                e.mcpUrl = MCP;
            }).show("paused and live");
            s.tap("Resume").show("resumed");
            Golden.check("screen-home-pause", log.text());
        }
    }

    @Test
    public void warnings() {
        live();
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.showAll("live, nothing to warn about");

        s.allow(true, true, true, false).show("battery optimization is back on");
        s.allow(false, true, true, false).show("notifications are off too");
        s.allow(false, true, false, false).show("notification access is off too");
        s.allow(false, false, false, false).show("everything is off");
        s.allow(true, true, true, true).show("all restored");

        long now = System.currentTimeMillis() / 1000L;
        s.state("the node key expires in under three days", e -> {
            e.tsKeyExpiringSoon = true;
            e.tsKeyExpiryAt = now + 3 * 86400L - 3600L;
        }).show("key expires in 3 days");
        s.tap("Console");
        s.state("the node key expires in an hour", e -> e.tsKeyExpiryAt = now + 3600L).show("key expires within 24 hours");
        s.state("Android stopped the app earlier", e -> e.recentBackgroundKillNotice =
                "Android stopped DroidPod in the background 2 hours ago.").show("the key warning comes first");
        s.state("the key is not expiring any more", e -> {
            e.tsKeyExpiringSoon = false;
            e.tsKeyExpiryAt = 0L;
        }).show("the stop notice shows");
        s.tap("Dismiss").show("dismissed");
        s.state("the key expired and still counts as expiring", e -> {
            e.tsKeyExpired = true;
            e.tsKeyExpiringSoon = true;
            e.tsKeyExpiryAt = now - 60L;
        }).show("no expiry warning once the key has expired");

        Golden.check("screen-home-warnings", log.text());
    }

    @Test
    public void clientsAndPairing() throws Exception {
        live();
        BridgeState.ConnectedClient claude = new BridgeState.ConnectedClient("client-claude-0123456789", "Claude", 1765500000L);
        BridgeState.ConnectedClient cursor = new BridgeState.ConnectedClient("c2", "Cursor", 0L);
        BridgeState.update(e -> {
            e.clientCount = 2;
            e.clientNames = "Claude, Cursor";
            e.connectedClients = Collections.unmodifiableList(Arrays.asList(claude, cursor));
        });
        String oneLeft = "{\"paused\":false,\"client_count\":1,\"clients\":["
                + "{\"client_id\":\"c2\",\"client_name\":\"Cursor\",\"created_at\":0}]}";
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel().status(oneLeft)) {
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.showAll("live with two clients");

            s.tap("Copy", 0);
            s.tap("Copy", 1);
            s.tap("Copy setup prompt");
            s.tap("Copy first prompt");
            s.tap("Share");

            s.tap("Revoke Claude");
            s.dismissDialog();
            s.tap("Revoke Claude");
            tsfunnel.answer("/control/revoke", 200, "{\"ok\":true}").hold("/control/revoke");
            s.confirmDialog().show("while the revoke is on its way");
            tsfunnel.release();
            s.then("tsfunnel answers").show("Claude is gone");
            s.refresh().show("after the next refresh");

            tsfunnel.answer("/control/revoke", 404, "{\"ok\":false,\"error\":\"unknown_client\"}");
            s.tap("Revoke Cursor");
            s.confirmDialog().refresh().show("a client that was already gone");

            s.state("two clients again", e -> {
                e.clientCount = 2;
                e.clientNames = "Claude, Cursor";
                e.connectedClients = Collections.unmodifiableList(Arrays.asList(claude, cursor));
            });
            tsfunnel.answer("/control/revoke", 500, "{\"ok\":false,\"error\":\"store_failed\"}");
            s.tap("Revoke Cursor");
            s.confirmDialog().refresh().show("a revoke the server refuses");

            s.state("two clients again", e -> {
                e.clientCount = 2;
                e.clientNames = "Claude, Cursor";
                e.connectedClients = Collections.unmodifiableList(Arrays.asList(claude, cursor));
            });
            tsfunnel.status(STATUS_NO_CLIENTS).answer("/control/revoke_all", 200, "{\"ok\":true,\"revoked_clients\":2}");
            s.tap("Revoke All");
            s.confirmDialog().refresh().show("everyone revoked");

            s.state("pairing locked for 30 seconds", e -> {
                e.pairingFailures = 5;
                e.pairingLockedUntilElapsed = SystemClock.elapsedRealtime() + 30_000L;
            }).show("locked, under a minute");
            s.state("pairing locked for a minute", e -> e.pairingLockedUntilElapsed = SystemClock.elapsedRealtime() + 60_000L)
                    .show("locked, 1 minute");
            s.state("pairing locked for a little over five minutes",
                    e -> e.pairingLockedUntilElapsed = SystemClock.elapsedRealtime() + 300_001L).show("locked, 6 minutes");
            tsfunnel.answer("/control/pairing_unlock", 200, "{\"ok\":true}");
            s.tap("Unlock").refresh().show("unlocked");

            s.tap("Protect sensitive apps").show("guard off");
            s.tap("Protect sensitive apps").show("guard on");
            s.tap("Control indicator").show("indicator off");
            s.tap("Control indicator").show("indicator on");

            Golden.check("screen-home-clients", log.text());
        }
    }

    @Test
    public void serverOutOfReach() {
        live();
        BridgeState.ConnectedClient claude = new BridgeState.ConnectedClient("c1", "Claude", 1765500000L);
        BridgeState.update(e -> {
            e.clientCount = 1;
            e.clientNames = "Claude";
            e.connectedClients = Collections.singletonList(claude);
            e.pairingFailures = 5;
            e.pairingLockedUntilElapsed = SystemClock.elapsedRealtime() + 120_000L;
        });
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.note("nothing is listening on tsfunnel's control port");
        s.tap("Revoke Claude");
        s.confirmDialog();
        s.state("the client is still listed", e -> {
            e.clientCount = 1;
            e.clientNames = "Claude";
            e.connectedClients = Collections.singletonList(claude);
        });
        s.tap("Revoke All");
        s.confirmDialog();
        s.tap("Unlock");
        s.tap("Pause");
        s.refresh().showAll("after four calls that could not reach the server");

        Golden.check("screen-home-unreachable", log.text());
    }
}
