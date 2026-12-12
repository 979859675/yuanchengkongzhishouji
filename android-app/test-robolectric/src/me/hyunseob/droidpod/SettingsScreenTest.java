package me.hyunseob.droidpod;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The Settings tab: network mode, hostname, the notification webhook and the system checks. */
@RunWith(RobolectricTestRunner.class)
public class SettingsScreenTest {
    // The order of the fields on the Settings tab.
    private static final int HOSTNAME = 0;
    private static final int WEBHOOK_URL = 1;
    private static final int WEBHOOK_SECRET = 2;
    private static final int WEBHOOK_APPS = 3;

    @Before
    public void installedSetUpAndLive() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://droidpod.tail1234.ts.net/mcp";
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
            e.clientCount = 0;
        });
    }

    @Test
    public void networkAndChecks() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.tap("Settings").showAll("Settings, everything in order");

        s.tap("System checks").show("checks opened");
        s.tap("System checks").show("checks closed");
        s.allow(true, false, true, false).show("two checks fail: they open by themselves");
        s.allow(true, true, true, true).show("and close again");

        s.tap("Public Funnel").show("the mode that is already on");
        s.tap("Tailnet Only").show("Tailnet Only");
        s.tap("Public Funnel").show("Public Funnel again");

        s.type(HOSTNAME, " My Phone_2! ");
        s.tap("Save & Restart").show("a hostname is cleaned before it is saved");
        s.type(HOSTNAME, "---");
        s.tap("Save & Restart").show("a hostname with nothing usable in it");

        s.state("the listener is down", e -> e.funnelReady = false).show("the Tailscale check opens while it is not live");
        s.back().show("back goes Home");
        s.back();

        Golden.check("screen-settings", log.text());
    }

    @Test
    public void webhook() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.tap("Settings").showAll("Settings, webhook off");

            s.tap("Send Test").show("a test with no URL");
            s.type(WEBHOOK_URL, "example.com/hook");
            s.tap("Save").show("a URL without http or https");
            s.type(WEBHOOK_URL, "  https://hooks.example.com/droidpod?token=abc123  ");
            s.type(WEBHOOK_SECRET, " s3cret-value ");
            s.type(WEBHOOK_APPS, "com.whatsapp  com.kakao.talk,,org.telegram.*");
            s.tap("Save").show("saved");

            s.state("a notification was delivered", e -> {
                e.webhookLast = "Last notification: 200 OK · 08:15";
                e.webhookLastOk = true;
            }).show("the last delivery, accepted");
            s.state("a notification was refused", e -> {
                e.webhookLast = "Last notification failed: 503 Service Unavailable · 08:16";
                e.webhookLastOk = false;
            }).show("the last delivery, refused");
            s.note("preference: paused");
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, true).commit();
            s.refresh().show("paused, with a last delivery");
            s.state("no delivery yet", e -> {
                e.webhookLast = "";
                e.webhookLastOk = true;
            }).show("paused, nothing delivered");
            s.note("preference: not paused");
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, false).commit();
            s.refresh().show("active again");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":true,\"status\":204}").hold("/control/webhook");
            s.tap("Send Test").show("while the test is on its way");
            tsfunnel.release();
            s.then("the receiver accepts it").show("test accepted");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false,\"status\":500,\"error\":\"500 Internal Server Error\"}");
            s.tap("Send Test").show("test refused by the receiver");
            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false}");
            s.tap("Send Test").show("test with no answer from the receiver");
            tsfunnel.close();
            s.note("tsfunnel stops");
            s.tap("Send Test").show("test while the server is down");

            s.type(WEBHOOK_URL, "");
            s.tap("Save").show("an empty URL turns the webhook off");

            Golden.check("screen-settings-webhook", log.text());
        }
    }
}
