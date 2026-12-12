package me.hyunseob.droidpod;

import java.io.IOException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/**
 * BridgeService's side of the control port: what it asks tsfunnel, what it
 * keeps of the answers, and the one gate every notification webhook passes.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeControlTest {
    private static final String TAILSCALE_OK = "\"tailscale\":{\"backend_state\":\"Running\",\"online\":true,"
            + "\"key_expired\":false,\"key_expiry_at\":0,\"key_expiring_soon\":false}";

    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    private static void poll(Transcript log, FakeTsfunnel tsfunnel, String what, String statusJson) {
        log.step("tsfunnel reports " + what);
        if (tsfunnel != null) tsfunnel.status(statusJson);
        BridgeService.pollControl(TestApp.app());
        log.effects();
    }

    @Test
    public void statusPoll() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/pause", 200, "{\"ok\":true}");
            Transcript log = new Transcript(tsfunnel);
            log.title("what the app keeps of tsfunnel's status");
            poll(log, tsfunnel, "nothing but that it is not paused", "{\"paused\":false}");
            poll(log, tsfunnel, "three clients, one without a name and one without an id",
                    "{\"paused\":false,\"client_count\":3,\"clients\":["
                    + "{\"client_id\":\"c1\",\"client_name\":\" Claude \",\"created_at\":1765500000},"
                    + "{\"client_id\":\"c2\",\"client_name\":\"\",\"created_at\":0},"
                    + "{\"client_id\":\"\",\"client_name\":\"Ghost\"}],"
                    + "\"pairing\":{\"failures\":3,\"locked_for_ms\":0}," + TAILSCALE_OK + "}");
            poll(log, tsfunnel, "the same again", "{\"paused\":false,\"client_count\":3,\"clients\":["
                    + "{\"client_id\":\"c1\",\"client_name\":\" Claude \",\"created_at\":1765500000},"
                    + "{\"client_id\":\"c2\",\"client_name\":\"\",\"created_at\":0},"
                    + "{\"client_id\":\"\",\"client_name\":\"Ghost\"}],"
                    + "\"pairing\":{\"failures\":3,\"locked_for_ms\":0}," + TAILSCALE_OK + "}");
            poll(log, tsfunnel, "clients without a count", "{\"paused\":false,\"clients\":["
                    + "{\"client_id\":\"c1\",\"client_name\":\"Claude\",\"created_at\":1765500000}]}");
            poll(log, tsfunnel, "pairing locked for 90 seconds",
                    "{\"paused\":false,\"client_count\":0,\"pairing\":{\"failures\":5,\"locked_for_ms\":90000}}");
            poll(log, tsfunnel, "pairing open again", "{\"paused\":false,\"client_count\":0}");

            log.title("the pause flag follows the phone's preference");
            poll(log, tsfunnel, "that it is paused, the phone is not", "{\"paused\":true,\"client_count\":0}");
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, true).commit();
            log.step("the phone is paused");
            log.effects();
            poll(log, tsfunnel, "that it is not paused, the phone is", "{\"client_count\":0}");
            poll(log, tsfunnel, "that it is paused, as the phone is", "{\"paused\":true,\"client_count\":0}");
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, false).commit();
            log.step("the phone is resumed");
            log.effects();

            log.title("the last webhook delivery");
            poll(log, tsfunnel, "a delivered notification", "{\"paused\":false,\"client_count\":0,"
                    + "\"webhook\":{\"last\":{\"event\":\"notification\",\"ok\":true,\"status\":204,\"at\":1765500600}}}");
            poll(log, tsfunnel, "the same delivery again, now marked failed", "{\"paused\":false,\"client_count\":0,"
                    + "\"webhook\":{\"last\":{\"event\":\"notification\",\"ok\":false,\"status\":500,\"error\":\"changed\",\"at\":1765500600}}}");
            poll(log, tsfunnel, "a later notification that failed", "{\"paused\":false,\"client_count\":0,"
                    + "\"webhook\":{\"last\":{\"event\":\"notification\",\"ok\":false,\"status\":503,"
                    + "\"error\":\"receiver answered 503\",\"at\":1765504260}}}");
            poll(log, tsfunnel, "a later notification that failed without a reason", "{\"paused\":false,\"client_count\":0,"
                    + "\"webhook\":{\"last\":{\"event\":\"notification\",\"ok\":false,\"at\":1765504320}}}");
            poll(log, tsfunnel, "a test delivery", "{\"paused\":false,\"client_count\":0,"
                    + "\"webhook\":{\"last\":{\"event\":\"test\",\"ok\":true,\"status\":200,\"at\":1765504380}}}");
            poll(log, tsfunnel, "a webhook that never delivered", "{\"paused\":false,\"client_count\":0,\"webhook\":{}}");
            Golden.check("control-status-poll", log.text());
        }
    }

    @Test
    public void tailscaleHealth() throws Exception {
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).commit();
        TestApp.allow(true, true, true, true);
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://pixel.tail1234.ts.net/mcp";
        });
        long now = System.currentTimeMillis() / 1000L;
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            log.title("set up and live: what tsfunnel says about Tailscale");
            poll(log, tsfunnel, "a healthy node", "{\"paused\":false,\"client_count\":0," + TAILSCALE_OK + "}");
            poll(log, tsfunnel, "a node that is starting", "{\"paused\":false,\"client_count\":0,"
                    + "\"tailscale\":{\"backend_state\":\"Starting\",\"online\":false}}");
            poll(log, tsfunnel, "nothing about Tailscale", "{\"paused\":false,\"client_count\":0}");
            poll(log, tsfunnel, "an empty Tailscale block", "{\"paused\":false,\"client_count\":0,\"tailscale\":{}}");
            poll(log, tsfunnel, "a node that needs a sign-in", "{\"paused\":false,\"client_count\":0,"
                    + "\"tailscale\":{\"backend_state\":\"NeedsLogin\",\"online\":false,"
                    + "\"auth_url\":\" https://login.tailscale.com/a/1a2b3c4d5e \"}}");
            poll(log, tsfunnel, "a sign-in link that is not Tailscale's", "{\"paused\":false,\"client_count\":0,"
                    + "\"tailscale\":{\"backend_state\":\"NeedsLogin\",\"online\":false,"
                    + "\"auth_url\":\"https://login.tailscale.com.evil.example/a/1\"}}");
            poll(log, tsfunnel, "a healthy node again", "{\"paused\":false,\"client_count\":0," + TAILSCALE_OK + "}");
            poll(log, tsfunnel, "a key that expires in under three days", "{\"paused\":false,\"client_count\":0,"
                    + "\"tailscale\":{\"backend_state\":\"Running\",\"online\":true,\"key_expired\":false,"
                    + "\"key_expiry_at\":" + (now + 3 * 86400L - 3600L) + ",\"key_expiring_soon\":true}}");
            poll(log, tsfunnel, "an expired key", "{\"paused\":false,\"client_count\":0,"
                    + "\"tailscale\":{\"backend_state\":\"NeedsLogin\",\"online\":false,\"key_expired\":true,"
                    + "\"key_expiry_at\":" + (now - 60L) + ",\"key_expiring_soon\":true}}");
            poll(log, tsfunnel, "a healthy node again", "{\"paused\":false,\"client_count\":0," + TAILSCALE_OK + "}");
            Golden.check("control-tailscale", log.text());
        }
    }

    @Test
    public void serverTrouble() throws Exception {
        BridgeState.ConnectedClient claude = new BridgeState.ConnectedClient("c1", "Claude", 1765500000L);
        Runnable oneClient = () -> BridgeState.update(e -> {
            e.clientCount = 1;
            e.clientNames = "Claude";
            e.connectedClients = java.util.Collections.singletonList(claude);
            e.pairingFailures = 2;
        });
        Transcript log = new Transcript();
        log.title("nothing listens on the control port");
        oneClient.run();
        log.effects();
        poll(log, null, "nothing", null);
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript withServer = new Transcript(tsfunnel);
            withServer.title("the control port answers, but not with a status");
            oneClient.run();
            withServer.effects();
            poll(withServer, tsfunnel.answer("/control/status", 500, "{\"ok\":false}"), "an error", "{}");
            tsfunnel.answer("/control/status", 500, "{\"ok\":false}");
            withServer.step("asked again");
            BridgeService.pollControl(TestApp.app());
            withServer.effects();
            oneClient.run();
            withServer.effects();
            tsfunnel.answer("/control/status", 200, "not json");
            withServer.step("tsfunnel answers with something that is not JSON");
            BridgeService.pollControl(TestApp.app());
            withServer.effects();
            oneClient.run();
            withServer.effects();
            tsfunnel.answer("/control/status", 200, "");
            withServer.step("tsfunnel answers with nothing");
            BridgeService.pollControl(TestApp.app());
            withServer.effects();
            oneClient.run();
            withServer.effects();
            tsfunnel.answer("/control/status", 200, "{\"paused\":true}").answer("/control/pause", 500, "{\"ok\":false}");
            withServer.step("tsfunnel is paused, the phone is not, and the pause call fails");
            BridgeService.pollControl(TestApp.app());
            withServer.effects();
            log.text(withServer.text());
        }
        Golden.check("control-server-trouble", log.text());
    }

    @Test
    public void pauseAndNetworkMode() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.status("{\"paused\":false,\"client_count\":0}").answer("/control/pause", 200, "{\"ok\":true}");
            Transcript log = new Transcript(tsfunnel);
            BridgeService service = TestApp.service();

            log.title("pause and resume, the service not running");
            log.step("pause");
            BridgeService.setPaused(TestApp.app(), true);
            log.effects();
            log.step("resume");
            tsfunnel.status("{\"paused\":true,\"client_count\":0}");
            BridgeService.setPaused(TestApp.app(), false);
            log.effects();

            log.title("pause and resume, the service running");
            TestApp.running(service);
            tsfunnel.status("{\"paused\":false,\"client_count\":0}");
            log.step("pause");
            BridgeService.setPaused(TestApp.app(), true);
            log.effects();
            log.step("pause again");
            tsfunnel.status("{\"paused\":true,\"client_count\":0}");
            BridgeService.setPaused(TestApp.app(), true);
            log.effects();
            log.step("resume");
            BridgeService.setPaused(TestApp.app(), false);
            log.effects();

            log.title("network mode, the service running");
            BridgeState.update(e -> e.funnelReady = true);
            log.effects();
            for (String mode : new String[] {"funnel", "tailnet", "tailnet", "something else", "tailnet", "", "tailnet"}) {
                log.step("set to \"" + mode + "\" (now " + BridgeService.networkMode(TestApp.app()) + ")");
                BridgeService.setNetworkMode(TestApp.app(), mode);
                log.effects();
            }
            log.title("network mode, the service not running");
            TestApp.running(null);
            BridgeState.update(e -> e.funnelReady = true);
            log.effects();
            for (String mode : new String[] {"tailnet", "funnel", "funnel"}) {
                log.step("set to \"" + mode + "\" (now " + BridgeService.networkMode(TestApp.app()) + ")");
                BridgeService.setNetworkMode(TestApp.app(), mode);
                log.effects();
            }
            log.title("the switches that are only preferences");
            log.step("guard off, on; indicator off, on");
            BridgeService.setSensitiveGuard(TestApp.app(), false);
            log.effects();
            BridgeService.setSensitiveGuard(TestApp.app(), true);
            log.effects();
            BridgeService.setShowOverlay(TestApp.app(), false);
            log.effects();
            BridgeService.setShowOverlay(TestApp.app(), true);
            log.effects();
            Golden.check("control-pause-and-mode", log.text());
        }
    }

    private interface Call {
        Object run() throws Exception;
    }

    private static void call(Transcript log, String what, Call c) {
        log.step(what);
        try {
            log.text("  returns: " + c.run());
        } catch (Exception e) {
            log.text("  throws: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        log.effects();
    }

    @Test
    public void clientsAndPairing() throws Exception {
        BridgeState.ConnectedClient claude = new BridgeState.ConnectedClient("c1", "Claude", 1765500000L);
        BridgeState.ConnectedClient unnamed = new BridgeState.ConnectedClient("c2", "", 0L);
        BridgeState.ConnectedClient cursor = new BridgeState.ConnectedClient("c3", "Cursor", 0L);
        Runnable three = () -> BridgeState.update(e -> {
            e.clientCount = 3;
            e.clientNames = "Claude, Cursor";
            e.connectedClients = java.util.Arrays.asList(claude, unnamed, cursor);
            e.pairingFailures = 5;
            e.pairingLockedUntilElapsed = android.os.SystemClock.elapsedRealtime() + 60_000L;
        });
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            three.run();
            log.title("revoking one client");
            log.effects();
            tsfunnel.answer("/control/revoke", 200, "{\"ok\":true}");
            call(log, "revoke c1, tsfunnel agrees", () -> BridgeService.revokeClient("c1"));
            call(log, "revoke a client the phone does not list, tsfunnel agrees", () -> BridgeService.revokeClient("zz"));
            tsfunnel.answer("/control/revoke", 404, "{\"ok\":false,\"error\":\"unknown_client\"}");
            call(log, "revoke c3, tsfunnel does not know it", () -> BridgeService.revokeClient("c3"));
            tsfunnel.answer("/control/revoke", 500, "{\"ok\":false,\"error\":\"store_failed\"}");
            call(log, "revoke c2, tsfunnel fails", () -> BridgeService.revokeClient("c2"));
            tsfunnel.answer("/control/revoke", 500, "");
            call(log, "revoke c2, tsfunnel fails without a body", () -> BridgeService.revokeClient("c2"));
            tsfunnel.answer("/control/revoke", 200, "{\"ok\":false}");
            call(log, "revoke c2, tsfunnel answers 200 but not ok", () -> BridgeService.revokeClient("c2"));

            log.title("revoking everyone");
            three.run();
            log.effects();
            tsfunnel.answer("/control/revoke_all", 200, "{\"ok\":true,\"revoked_clients\":3}");
            call(log, "tsfunnel agrees", () -> BridgeService.revokeAll());
            three.run();
            log.effects();
            tsfunnel.answer("/control/revoke_all", 200, "{\"ok\":true}");
            call(log, "tsfunnel agrees without a count", () -> BridgeService.revokeAll());
            three.run();
            log.effects();
            tsfunnel.answer("/control/revoke_all", 200, "{\"ok\":false,\"error\":\"store_failed\"}");
            call(log, "tsfunnel answers 200 but not ok", () -> BridgeService.revokeAll());
            tsfunnel.answer("/control/revoke_all", 500, "{\"ok\":false,\"error\":\"store_failed\"}");
            call(log, "tsfunnel fails", () -> BridgeService.revokeAll());

            log.title("unlocking pairing");
            call(log, "time left on the lock", () -> BridgeService.pairingLockRemainingMs());
            tsfunnel.answer("/control/pairing_unlock", 200, "{\"ok\":false,\"error\":\"store_failed\"}");
            call(log, "tsfunnel answers 200 but not ok", () -> {
                BridgeService.unlockPairing();
                return "nothing";
            });
            tsfunnel.answer("/control/pairing_unlock", 200, "{\"ok\":true}");
            call(log, "tsfunnel agrees", () -> {
                BridgeService.unlockPairing();
                return "nothing";
            });
            call(log, "time left on the lock", () -> BridgeService.pairingLockRemainingMs());
            Golden.check("control-clients", log.text());
        }
    }

    @Test
    public void clientsWithoutTheServer() {
        BridgeState.ConnectedClient claude = new BridgeState.ConnectedClient("c1", "Claude", 1765500000L);
        BridgeState.update(e -> {
            e.clientCount = 1;
            e.clientNames = "Claude";
            e.connectedClients = java.util.Collections.singletonList(claude);
            e.pairingFailures = 5;
            e.pairingLockedUntilElapsed = android.os.SystemClock.elapsedRealtime() + 60_000L;
        });
        Transcript log = new Transcript();
        log.title("nothing listens on the control port");
        call(log, "revoke c1", () -> BridgeService.revokeClient("c1"));
        call(log, "revoke everyone", () -> BridgeService.revokeAll());
        call(log, "unlock pairing", () -> {
            BridgeService.unlockPairing();
            return "nothing";
        });
        Golden.check("control-clients-unreachable", log.text());
    }

    private static JSONObject notification(String pkg, String title, String text) throws Exception {
        return new JSONObject().put("id", "n1").put("package", pkg).put("title", title).put("text", text)
                .put("timestamp", 1765500000000L).put("replyable", true);
    }

    private static void push(Transcript log, String what, JSONObject notification) {
        log.step(what);
        log.text("  accepted: " + BridgeService.dispatchNotificationWebhook(TestApp.app(), notification));
        log.effects();
    }

    @Test
    public void webhookGate() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/webhook", 200, "{\"ok\":true}");
            Transcript log = new Transcript(tsfunnel);
            log.title("which notifications reach the webhook");
            push(log, "no webhook is set", notification("com.whatsapp", "Alice", "hi"));

            log.step("a webhook is saved, with a secret and no filter");
            BridgeState.update(e -> {
                e.webhookLast = "Last notification: 204 OK · 10:10";
                e.webhookLastOk = false;
            });
            BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod?token=t0k3n", "s3cr3t-s3cr3t", "");
            log.effects();
            push(log, "a message from WhatsApp", notification("com.whatsapp", "Alice", "hi"));
            push(log, "a notification with no package", new JSONObject().put("title", "x"));
            push(log, "DroidPod's own notification", notification("me.hyunseob.droidpod", "DroidPod", "Serving"));
            push(log, "a password manager's notification", notification("com.x8bit.bitwarden", "Bitwarden", "Vault unlocked"));
            StringBuilder longText = new StringBuilder();
            for (int i = 0; i < 4100; i++) longText.append((char) ('a' + i % 26));
            push(log, "a title of 310 characters and a text of 4100",
                    notification("com.whatsapp", longText.substring(0, 310), longText.toString()));
            push(log, "a title of 300 characters and a text of 4000",
                    notification("com.whatsapp", longText.substring(0, 300), longText.substring(0, 4000)));
            push(log, "extra fields are passed on", notification("com.kakao.talk", "Bob", "yo").put("room", "Friends")
                    .put("reply_key", "k1"));

            log.step("Sensitive App Guard off");
            BridgeService.setSensitiveGuard(TestApp.app(), false);
            log.effects();
            push(log, "a password manager's notification", notification("com.x8bit.bitwarden", "Bitwarden", "Vault unlocked"));
            BridgeService.setSensitiveGuard(TestApp.app(), true);

            log.step("paused");
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, true).commit();
            log.effects();
            push(log, "a message from WhatsApp", notification("com.whatsapp", "Alice", "hi"));
            TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, false).commit();

            log.step("the filter is saved as \"com.whatsapp,  com.kakao.*\\n\"; no secret");
            BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod?token=t0k3n", "",
                    "com.whatsapp,  com.kakao.*\n");
            log.effects();
            push(log, "WhatsApp", notification("com.whatsapp", "Alice", "hi"));
            push(log, "WhatsApp Business", notification("com.whatsapp.w4b", "Alice", "hi"));
            push(log, "KakaoTalk", notification("com.kakao.talk", "Bob", "yo"));
            push(log, "Telegram", notification("org.telegram.messenger", "Carol", "hey"));

            log.step("tsfunnel does not take the handoff");
            tsfunnel.answer("/control/webhook", 500, "{\"ok\":false}");
            log.effects();
            push(log, "WhatsApp", notification("com.whatsapp", "Alice", "hi"));

            log.step("the webhook is switched off");
            BridgeService.saveWebhook(TestApp.app(), "", "", "");
            log.effects();
            push(log, "WhatsApp", notification("com.whatsapp", "Alice", "hi"));
            Golden.check("webhook-gate", log.text());
        }
    }

    @Test
    public void webhookTest() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod", "s3cr3t-s3cr3t", "");
            log.rebase();
            log.title("Send Test, by what tsfunnel reports back");
            String[][] answers = {
                {"the receiver answered 200", "200", "{\"ok\":true,\"status\":200}"},
                {"the receiver answered 204", "200", "{\"ok\":true,\"status\":204}"},
                {"the receiver answered 500", "200", "{\"ok\":false,\"status\":500,\"error\":\"receiver answered 500\"}"},
                {"no reason given", "200", "{\"ok\":false}"},
                {"tsfunnel refuses the URL", "400", "{\"ok\":false,\"error\":\"webhook URL must be public\"}"},
                {"an empty answer", "200", ""},
                {"not JSON", "200", "oops"},
            };
            for (String[] a : answers) {
                tsfunnel.answer("/control/webhook", Integer.parseInt(a[1]), a[2]);
                call(log, a[0], () -> BridgeService.sendTestWebhook(TestApp.app()));
            }
            Golden.check("webhook-test", log.text());
        }
    }

    @Test
    public void webhookTestWithoutTheServer() {
        BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod", "s3cr3t-s3cr3t", "");
        Transcript log = new Transcript();
        log.title("nothing listens on the control port");
        call(log, "Send Test", () -> BridgeService.sendTestWebhook(TestApp.app()));
        Golden.check("webhook-test-unreachable", log.text());
    }

    @Test
    public void smallRules() throws IOException {
        StringBuilder out = new StringBuilder();
        out.append("== package filter: filter | package -> passes\n");
        String[][] filters = {
            {null, "com.whatsapp"}, {"", "com.whatsapp"}, {"  ", "com.whatsapp"}, {",", "com.whatsapp"},
            {"com.whatsapp", "com.whatsapp"}, {"com.whatsapp", "com.whatsapp.w4b"}, {"com.whatsapp", "COM.WHATSAPP"},
            {"com.whatsapp.*", "com.whatsapp"}, {"com.whatsapp.*", "com.whatsapp.w4b"},
            {"com.whatsapp.*", "com.whatsappx"}, {"com.kakao.talk, com.whatsapp", "com.whatsapp"},
            {"com.kakao.talk\ncom.whatsapp", "com.whatsapp"}, {"com.kakao.talk;com.whatsapp", "com.whatsapp"},
            {"*", "com.whatsapp"}, {".*", "com.whatsapp"}, {"com.*", "com"}, {"com.*", "org.telegram.messenger"},
        };
        for (String[] f : filters) {
            out.append("  ").append(f[0] == null ? "null" : ScreenDump.quote(f[0])).append(" | ").append(f[1]).append(" -> ")
                    .append(BridgeService.matchesPackageFilter(f[0], f[1])).append('\n');
        }

        out.append("== what counts as a webhook URL\n");
        for (String url : new String[] {"https://example.com/hook", "http://10.0.0.5:8080/hook", "HTTPS://EXAMPLE.COM",
            "example.com/hook", "https://", "https:///hook", "ftp://example.com/hook", "javascript:alert(1)", "",
            " https://example.com/hook", "https://user:pw@example.com/hook"}) {
            out.append("  ").append(ScreenDump.quote(url)).append(" -> ").append(BridgeService.looksLikeWebhookUrl(url)).append('\n');
        }

        out.append("== what is blanked out of DroidPod's own screen (code 123456, webhook saved)\n");
        BridgeService.getPairingCode(TestApp.app());
        BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod?token=t0k3n", "s3cr3t-s3cr3t", "");
        for (String text : new String[] {"123456", "Pairing code: 123456.", "123 456", "1 2 3 4 5 6", "123-456", "123.456",
            "123_456", "123 456", "123–456", "12 34 56 and 123456", "1234567", "0123456", "12345", "123/456",
            "123,456", "654321", "", "https://hooks.example.com/droidpod?token=t0k3n", "POST https://hooks.example.com/droidpod?token=t0k3n now",
            "https://hooks.example.com/droidpod", "secret s3cr3t-s3cr3t!", "S3CR3T-S3CR3T", "s3cr3t-s3cr3t123456"}) {
            out.append("  ").append(ScreenDump.quote(text)).append(" -> ")
                    .append(ScreenDump.quote(BridgeService.redactOwnSecrets(text))).append('\n');
        }
        out.append("  null -> ").append(BridgeService.redactOwnSecrets(null)).append('\n');

        out.append("== a webhook URL or secret of three characters is not blanked out\n");
        BridgeService.saveWebhook(TestApp.app(), "abc", "xyz", "");
        out.append("  ").append(ScreenDump.quote(BridgeService.redactOwnSecrets("abc xyz s3cr3t-s3cr3t"))).append('\n');

        out.append("== days until the key expires\n");
        long now = System.currentTimeMillis() / 1000L;
        long[][] expiries = {{0, 0}, {1, -60}, {1, 60}, {1, 86400 - 60}, {1, 86400 + 60}, {1, 3 * 86400 - 60}, {1, 30 * 86400L + 60}};
        for (long[] e : expiries) {
            long at = e[0] == 0 ? 0L : now + e[1];
            BridgeState.update(s -> s.tsKeyExpiryAt = at);
            out.append("  ").append(e[0] == 0 ? "no expiry" : (e[1] < 0 ? e[1] + " s ago" : "in " + e[1] + " s"))
                    .append(" -> ").append(BridgeService.daysUntilKeyExpiry()).append('\n');
        }
        Golden.check("small-rules", out.toString());
    }
}
