package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.Lock;
import org.json.JSONArray;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * What BridgeService answers to each RPC before the accessibility service
 * comes into it: the gates (paused, busy, a service that is not enabled),
 * the arguments it refuses, phone_status, and the journal of inputs.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeDispatchTest {
    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    @Test
    public void nothingEnabled() {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("no accessibility service, no notification access");
        b.call("pairing_code", "{}");
        b.call("get_tree", "{}");
        b.call("screenshot", "{}");
        b.call("wait", "{\"text\":\"Done\"}");
        b.call("get_notifications", "{}");
        b.call("reply_notification", "{\"key\":\"k1\",\"message\":\"On my way\"}");
        b.call("reply_notification", "{\"key\":\"k1\",\"message\":\"On my way\",\"operation_id\":\"op-0123456789-0123456789-0123456789-0123456789\"}");
        b.call("list_apps", "{}");
        b.call("list_apps", "{\"query\":\"maps\"}");
        b.call("reboot", "{}");
        b.call("", "{}");

        log.title("inputs: refused, and what the journal keeps of each");
        b.call("click", "{\"node_id\":12}");
        b.call("click", "{\"text\":\"Send\"}");
        b.call("click", "{\"text\":\"A label that is a good deal longer than forty characters\",\"res_id\":\"com.app:id/send\"}");
        b.call("click", "{\"res_id\":\"com.app:id/send\",\"long_click\":true}");
        b.call("click", "{\"x\":540,\"y\":1200}");
        b.call("click", "{}");
        b.call("type", "{\"text\":\"a secret message\"}");
        b.call("type", "{\"text\":\"more\",\"append\":true,\"node_id\":7,\"submit\":true}");
        b.call("type", "{}");
        b.call("type", "{\"text\":null}");
        b.call("scroll", "{}");
        b.call("scroll", "{\"direction\":\"up\",\"until_text\":\"Terms of service\"}");
        b.call("scroll", "{\"x1\":100,\"y1\":1500,\"x2\":100,\"y2\":300}");
        b.call("global_action", "{\"action\":\"back\"}");
        b.call("global_action", "{}");

        log.title("a failed input without its screen");
        b.call("click", "{\"text\":\"Send\",\"return_tree\":false}");
        Golden.check("rpc-nothing-enabled", log.text());
    }

    @Test
    public void openAppAndUrl() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("open_app with no apps installed");
        b.call("open_app", "{}");
        b.call("open_app", "{\"app\":\"  \"}");
        b.call("open_app", "{\"app\":\"Maps\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_app", "{\"app\":\" com.x8bit.bitwarden \"}");
        b.call("open_app", "{\"app\":\"keepass2android.keepass2android\"}");

        log.title("open_url");
        b.call("open_url", "{}");
        b.call("open_url", "{\"url\":\"example.com/page\"}");
        b.call("open_url", "{\"url\":\"https://\"}");
        b.call("open_url", "{\"url\":\"intent://scan/#Intent;scheme=zxing;end\"}");
        b.call("open_url", "{\"url\":\"JavaScript:alert(1)\"}");
        b.call("open_url", "{\"url\":\"file:///sdcard/Download/a.pdf\",\"allow_deep_link\":true}");
        b.call("open_url", "{\"url\":\"content://media/external/images/1\"}");
        b.call("open_url", "{\"url\":\"tel:+15550100\"}");
        b.call("open_url", "{\"url\":\"tel:+15550100\",\"allow_deep_link\":true}");
        b.call("open_url", "{\"url\":\"  HTTPS://Example.com/Path?q=1#top  \"}");
        b.call("open_url", "{\"url\":\"http://example.com\"}");

        log.title("the same with the phone locked");
        KeyguardManager km = (KeyguardManager) TestApp.app().getSystemService(Context.KEYGUARD_SERVICE);
        shadowOf(km).setKeyguardLocked(true);
        b.call("open_url", "{\"url\":\"https://example.com\"}");
        b.call("open_url", "{\"url\":\"example.com\"}");
        b.call("open_app", "{\"app\":\"Maps\"}");
        shadowOf(km).setKeyguardLocked(false);

        log.title("Sensitive App Guard off");
        BridgeService.setSensitiveGuard(TestApp.app(), false);
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        Golden.check("rpc-open", log.text());
    }

    @Test
    public void installedApps() throws Exception {
        launcher("com.google.android.apps.maps", "MapsActivity");
        launcher("com.example.maps.offline", "Main");
        launcher("com.whatsapp", "Main");
        launcher("com.x8bit.bitwarden", "MainActivity");
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("four apps on the launcher, one of them protected");
        b.call("list_apps", "{}");
        b.call("list_apps", "{\"query\":\" MAPS \"}");
        b.call("list_apps", "{\"query\":\"nothing\"}");
        b.call("open_app", "{\"app\":\"maps\"}");
        b.call("open_app", "{\"app\":\"com.whatsapp\"}");
        b.call("open_app", "{\"app\":\"whatsapp\"}");
        b.call("open_app", "{\"app\":\"bitwarden\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_app", "{\"app\":\"telegram\"}");
        log.title("Sensitive App Guard off");
        BridgeService.setSensitiveGuard(TestApp.app(), false);
        b.call("open_app", "{\"app\":\"bitwarden\"}");
        Golden.check("rpc-installed-apps", log.text());
    }

    private static void launcher(String pkg, String activity) throws Exception {
        ComponentName name = new ComponentName(pkg, pkg + "." + activity);
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(name);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(name, filter);
    }

    @Test
    public void status() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("phone_status on a fresh install");
        b.callPretty("status", "{}");

        log.title("after three inputs, live, with everything it can report");
        b.call("click", "{\"text\":\"Send\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_url", "{\"url\":\"https://example.com/a\"}");
        TestApp.allow(true, false, false, true);
        TestApp.prefs().edit().putString(BridgeService.KEY_NETWORK_MODE, BridgeService.MODE_TAILNET).commit();
        long now = System.currentTimeMillis() / 1000L;
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://pixel.tail1234.ts.net/mcp";
            e.tsKeyExpiringSoon = true;
            e.tsKeyExpiryAt = now + 3 * 86400L - 3600L;
            e.recentBackgroundKillNotice = "Android stopped DroidPod in the background 2 hours ago.";
            e.setupError = "MagicDNS is off";
        });
        PhoneAccessibilityService.lastPackage = "com.x8bit.bitwarden";
        b.callPretty("status", "{}");

        log.title("key expired, offline, guard off");
        BridgeService.setSensitiveGuard(TestApp.app(), false);
        BridgeState.update(e -> {
            e.funnelReady = false;
            e.tsOnline = false;
            e.tsKeyExpired = true;
            e.recentBackgroundKillNotice = "";
            e.setupError = "";
        });
        b.callPretty("status", "{}");

        log.title("the journal keeps the last five inputs");
        for (int i = 1; i <= 6; i++) b.call("click", "{\"node_id\":" + i + "}");
        JSONArray journal = ReflectionHelpers.callStaticMethod(BridgeService.class, "journalJson");
        for (String line : Bridge.stable(journal.toString(2)).split("\n")) log.text("  " + line);

        log.title("status issues, every service enabled and every permission granted");
        BridgeState.update(e -> {
            e.tsKeyExpired = false;
            e.tsKeyExpiringSoon = false;
            e.tsKeyExpiryAt = 0L;
        });
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, one missing at a time");
        log.text("  " + issues(false, true, true, true));
        log.text("  " + issues(true, false, true, true));
        log.text("  " + issues(true, true, false, true));
        log.text("  " + issues(true, true, true, false));
        log.title("status issues, expiring soon without a date");
        BridgeState.update(e -> e.tsKeyExpiringSoon = true);
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, expiring within the hour");
        BridgeState.update(e -> e.tsKeyExpiryAt = now + 3600L);
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, expiry date already passed");
        BridgeState.update(e -> e.tsKeyExpiryAt = now - 60L);
        log.text("  " + issues(true, true, true, true));
        Golden.check("rpc-status", log.text());
    }

    private static String issues(boolean accessibility, boolean listener, boolean battery, boolean notifications) {
        JSONArray issues = ReflectionHelpers.callStaticMethod(BridgeService.class, "collectStatusIssues",
                ClassParameter.from(boolean.class, accessibility), ClassParameter.from(boolean.class, listener),
                ClassParameter.from(boolean.class, battery), ClassParameter.from(boolean.class, notifications));
        return issues.toString();
    }

    @Test
    public void pausedAndBusy() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("paused: everything is refused except the consent page's code lookup");
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, true).commit();
        log.effects();
        for (String action : new String[] {"status", "get_tree", "screenshot", "wait", "list_apps", "get_notifications",
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification", "reboot"}) {
            b.call(action, "{}");
        }
        b.call("pairing_code", "{}");
        TestApp.prefs().edit().putBoolean(BridgeService.KEY_PAUSED, false).commit();
        log.effects();

        log.title("another input is still running");
        Lock inputLock = ReflectionHelpers.getStaticField(BridgeService.class, "inputLock");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            inputLock.lock();
            try {
                ReflectionHelpers.setStaticField(BridgeService.class, "busyWith", "scroll");
                locked.countDown();
                finish.await();
            } catch (InterruptedException e) {
                // The test is over.
            } finally {
                ReflectionHelpers.setStaticField(BridgeService.class, "busyWith", "");
                inputLock.unlock();
            }
        });
        other.start();
        locked.await();
        try {
            for (String action : new String[] {"click", "type", "scroll", "global_action", "open_app", "open_url",
                "reply_notification"}) {
                b.call(action, "{}");
            }
            b.call("get_tree", "{}");
            b.call("get_notifications", "{}");
            log.step("status names the input that is running");
            log.text("  busy_with: " + b.dispatch("status", "{}").optString("busy_with", "(absent)"));
        } finally {
            finish.countDown();
            other.join();
        }
        log.step("the input ends");
        log.text("  busy_with: " + b.dispatch("status", "{}").optString("busy_with", "(absent)"));
        b.call("click", "{}");
        Golden.check("rpc-paused-and-busy", log.text());
    }

    @Test
    public void rpcOverTheLocalLink() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("the RPC port, as tsfunnel calls it over the sealed link");
        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket sock = server.accept();
                        Thread one = new Thread(() -> ReflectionHelpers.callInstanceMethod(b.service, "handleLocalHttp",
                                ClassParameter.from(Socket.class, sock)));
                        one.setDaemon(true);
                        one.start();
                    } catch (Exception e) {
                        // Closed.
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();
            String base = "http://127.0.0.1:" + server.getLocalPort();
            LocalLink tsfunnel = new LocalLink(TestApp.linkSecret());

            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"click\",\"params\":{\"text\":\"Send\"},"
                    + "\"caller_id\":\"c1\",\"caller_name\":\"Claude\",\"deadline_ms\":5000,\"lease_ttl_ms\":30000}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"get_notifications\",\"params\":{\"limit\":5}}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"list_apps\",\"params\":\"not an object\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "not json");
            rpc(log, tsfunnel, base, "POST", "/rpc", "");
            rpc(log, tsfunnel, base, "POST", "/rpc", "[1,2]");
            rpc(log, tsfunnel, base, "GET", "/rpc", "");
            rpc(log, tsfunnel, base, "POST", "/", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc/extra", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/control/status", "{}");

            log.title("a caller without this launch's secret");
            rpc(log, new LocalLink("0000000000000000000000000000000000000000000000000000000000000000"), base,
                    "POST", "/rpc", "{\"action\":\"pairing_code\"}");
            rpc(log, new LocalLink(""), base, "POST", "/rpc", "{\"action\":\"pairing_code\"}");
        }
        log.effects();
        Golden.check("rpc-local-link", log.text());
    }

    private static void rpc(Transcript log, LocalLink from, String base, String method, String path, String body) {
        log.step(method + " " + path + " " + body);
        try {
            LocalLink.Answer a = from.call(base, method, path, body.getBytes(StandardCharsets.UTF_8), 1500, 5000);
            log.text("  answers: " + a.status + " " + Bridge.stable(new String(a.body, StandardCharsets.UTF_8)));
        } catch (LocalLink.LinkException e) {
            log.text("  refused: " + e.getMessage() + (e.sent ? " (the request was sent)" : " (nothing was sent)"));
        }
    }
}
