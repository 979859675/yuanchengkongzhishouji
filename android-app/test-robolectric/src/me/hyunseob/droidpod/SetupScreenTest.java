package me.hyunseob.droidpod;

import android.os.SystemClock;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The first-run setup screen, step by step, as the recorded file has it. */
@RunWith(RobolectricTestRunner.class)
public class SetupScreenTest {
    private static final String LOGIN = "https://login.tailscale.com/a/1a2b3c4d";
    private static final String MCP = "https://droidpod.tail1234.ts.net/mcp";

    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    @Test
    public void setupFromFirstLaunchToLive() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.showAll("first launch, nothing allowed");

        s.tap("Allow Notifications");
        s.allow(true, false, false, false).show("notifications allowed");
        s.tap("Open Accessibility Settings");
        s.tap("Open App Info");
        s.tap("Battery optimization").show("the user opens step 4 early");
        s.tap("Battery optimization").show("and closes it again");
        s.tap("Notifications").show("a finished step does not open");
        s.allow(true, true, false, false).show("accessibility service on");
        s.tap("Open Notification Access");
        s.allow(true, true, true, false).show("notification access on");
        s.tap("Allow Background Use");
        s.allow(true, true, true, true).show("battery unrestricted: only Tailscale is left");

        s.state("tsfunnel has a sign-in link", e -> e.authUrl = LOGIN).show("sign-in needed");
        s.tap("Open Tailscale Login");
        s.state("a sign-in link that is not on tailscale.com", e -> e.authUrl = "https://tailscale.com.example.org/a/1")
                .show("the same step with the other link");
        s.tap("Open Tailscale Login");
        s.state("signed in, the address is known", e -> {
            e.authUrl = "";
            e.mcpUrl = MCP;
            e.lastStatus = "Joined the tailnet. Opening Funnel…";
        }).show("opening Funnel");
        s.state("a certificate is being issued", e -> {
            e.certProvisioning = true;
            e.certProvisioningSince = SystemClock.elapsedRealtime();
        }).show("issuing the certificate");
        s.advance(30).show("30 seconds in");
        s.advance(45).show("75 seconds in");

        s.state("Funnel is not enabled for the tailnet", e -> {
            e.certProvisioning = false;
            e.certProvisioningSince = 0L;
            e.setupError = "Funnel is not enabled for this tailnet.";
            e.lastStatus = "Funnel is not enabled for this tailnet yet.";
        }).show("Funnel has to be enabled");
        s.tap("Open Funnel Settings");
        s.state("tsfunnel passes on Tailscale's help link",
                e -> e.funnelHelpUrl = "https://login.tailscale.com/f/funnel?node=n1234");
        s.tap("Open Funnel Settings");
        s.state("the error names HTTPS", e -> e.setupError = "HTTPS certificates are not enabled for this tailnet.")
                .show("HTTPS has to be enabled");

        s.tap("Want private tailnet-only access instead of Public Funnel? Switch mode in Settings →")
                .showAll("the hint leads to Settings");
        s.tap("Tailnet Only").show("Tailnet Only chosen");
        s.tap("Home").showAll("back on setup, in Tailnet Only");
        s.tap("Open DNS Settings");

        s.state("the listener is up", e -> {
            e.setupError = "";
            e.funnelHelpUrl = "";
            e.funnelReady = true;
            e.lastStatus = "Serving MCP on your Tailnet only.";
        }).showAll("all five ready: setup gives way to Home");

        Golden.check("screen-setup", log.text());
    }

    @Test
    public void liveInstallWithoutPermissionsSkipsSetup() {
        Transcript log = new Transcript();
        log.step("state: the listener is already up, as after an update from an older version");
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = MCP;
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
        });
        Screen s = Screen.launch(log);
        s.showAll("Home, with a warning, not setup");
        s.tap("Fix").showAll("Fix opens Settings with the checks open");
        s.tap("Allow", 0);
        s.tap("Open Settings", 0);
        s.tap("Open Settings", 1);
        s.tap("Allow", 1);
        s.tap("Open App Info");
        s.tap("System checks").show("the checks stay open while something is missing");
        s.back().show("back goes Home");

        Golden.check("screen-setup-skipped", log.text());
    }
}
