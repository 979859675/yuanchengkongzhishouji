package me.hyunseob.droidpod;

import android.content.Intent;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** Tailscale settings that arrive as extras on the intent that opens the app (how adb provisions a device). */
@RunWith(RobolectricTestRunner.class)
public class IncomingIntentTest {
    // Made up; only its shape matters.
    private static final String KEY = "tskey-auth-kTESTtest1CNTRL-0123456789abcdef";

    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    private static Intent open(String hostname, String authKey) {
        Intent i = new Intent(TestApp.app(), MainActivity.class);
        if (hostname != null) i.putExtra(BridgeService.KEY_HOSTNAME, hostname);
        if (authKey != null) i.putExtra(BridgeService.KEY_AUTHKEY, authKey);
        return i;
    }

    @Test
    public void settingsAreOfferedAndAppliedOnlyOnConfirm() {
        Transcript log = new Transcript();

        log.title("a hostname and an auth key, confirmed");
        Screen s = Screen.launch(log, open(" Pixel 7_Pro ", "  " + KEY + " "));
        log.text("  extras left on the intent: " + Transcript.describe(s.activity.getIntent()));
        s.confirmDialog();
        s.tap("Settings").showAll("the hostname field shows what was applied");

        log.title("the same settings, ignored");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open("pixel7pro", KEY));
        s.dismissDialog();

        log.title("only a hostname");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open("pixel7pro", null));
        s.confirmDialog();

        log.title("only an auth key");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open(null, KEY));
        s.confirmDialog();

        log.title("the hostname that is already set, and nothing else");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open(BridgeService.DEFAULT_HOSTNAME, null));

        log.title("a hostname with nothing usable in it");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open("!!!", null));

        log.title("an auth key that is not a Tailscale key");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open(null, "hunter2"));

        log.title("a bad key with a new hostname: the hostname is still offered");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open("tablet", "tskey-with a space"));
        s.dismissDialog();

        log.title("a second request while the first is still on screen");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open("first", null));
        s.newIntent(open("second", KEY));
        s.confirmDialog();

        log.title("an ordinary launch");
        TestApp.reset();
        log.rebase();
        s = Screen.launch(log, open(null, null));

        Golden.check("screen-incoming-intent", log.text());
    }
}
