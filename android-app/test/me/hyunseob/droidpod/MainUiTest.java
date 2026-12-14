package me.hyunseob.droidpod;

/** What the main screen shows for a given state, worked out without a view. */
final class MainUiTest {
    private static final long NOW = 1_765_500_000L;

    static void run() {
        banner();
        tailscaleStep();
        setup();
        cards();
        connectionNames();
        localized();
        BridgeState.update(bs -> reset(bs));
    }

    private static void reset(BridgeState.Editor bs) {
        bs.funnelReady = false;
        bs.mcpUrl = "";
        bs.authUrl = "";
        bs.lastStatus = "Starting…";
        bs.setupError = "";
        bs.funnelHelpUrl = "";
        bs.certProvisioning = false;
        bs.certProvisioningSince = 0L;
        bs.tsOnline = true;
        bs.tsKeyExpired = false;
        bs.tsKeyExpiryAt = 0L;
        bs.tsKeyExpiringSoon = false;
        bs.recentBackgroundKillNotice = "";
        bs.clientCount = -1;
        bs.clientNames = "";
        bs.pairingLockedUntilElapsed = 0L;
        bs.webhookLast = "";
        bs.webhookLastOk = true;
    }

    /** A phone with every permission granted, in the state setup prepares. */
    private static MainUi.Inputs inputs(BridgeState.Edit setup) {
        MainUi.Inputs in = new MainUi.Inputs();
        in.st = BridgeState.update(bs -> {
            reset(bs);
            setup.apply(bs);
        });
        in.notifOk = true;
        in.accessOk = true;
        in.accessConnected = true;
        in.listenerOk = true;
        in.listenerConnected = true;
        in.batteryOk = true;
        in.setupCompletedOnce = true;
        in.activeTab = MainUi.TAB_HOME;
        in.manualSetupStep = -1;
        in.sdk = 36;
        in.elapsedNow = 100_000L;
        in.nowSeconds = NOW;
        in.pairingCode = "123456";
        return in;
    }

    private static void connectionNames() {
        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.mcpUrl = "https://droidpod-1.green-fox.ts.net/mcp";
        });
        Check.eq("Device   droidpod-1\nTailnet  green-fox", MainUi.of(in).connectionNames,
                "show the issued name including any collision suffix");
        in.paused = true;
        Check.eq(null, MainUi.of(in).connectionNames, "hide setup names while paused");
        for (String url : new String[]{"", "https://p.ts.net/mcp", "https://p.t.ts.net:444/mcp",
                "https://p.t.ts.net/mcp?x", "https://p.t.ts.net.example.org/mcp"}) {
            MainUi ui = MainUi.of(inputs(bs -> { bs.funnelReady = true; bs.mcpUrl = url; }));
            Check.eq(null, ui.connectionNames, "do not shorten unsupported addresses");
            if (!url.isEmpty()) Check.eq(url, ui.urlText, "keep the full address");
        }
    }

    private static void banner() {
        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.clientCount = 2;
        });
        MainUi ui = MainUi.of(in);
        Check.eq("Live · Public Funnel", ui.statusTitle, "a live server says so");
        Check.eq("2 clients · TLS active", ui.statusDetail, "with the clients counted");
        Check.eq(MainUi.Tone.GREEN, ui.bannerTone, "in green");
        Check.eq("Pause", ui.statusAction, "and offers to pause");
        Check.that(!ui.statusPrimary && ui.statusRun.act == MainUi.Act.TOGGLE_PAUSE, "as a quiet button");

        in.paused = true;
        ui = MainUi.of(in);
        Check.eq("Paused", ui.statusTitle, "a paused server says so even while live");
        Check.that(ui.statusPrimary && "Resume".equals(ui.statusAction), "and puts Resume forward");

        in = inputs(bs -> {
            bs.funnelReady = true;
            bs.tsOnline = false;
        });
        ui = MainUi.of(in);
        Check.eq("Reconnecting…", ui.statusTitle, "an outage while live reads as reconnecting");
        Check.that(ui.spinning && ui.bannerTone == MainUi.Tone.AMBER, "with a spinner on amber");

        in = inputs(bs -> {
            bs.authUrl = "https://login.tailscale.com/a/1";
            bs.tsKeyExpired = true;
        });
        in.paused = true;
        ui = MainUi.of(in);
        Check.eq("Tailscale key expired", ui.statusTitle, "a needed sign-in wins over the pause");
        Check.eq(MainUi.Act.OPEN_TAILSCALE, ui.statusRun.act, "and its button opens the sign-in link");
        Check.eq("https://login.tailscale.com/a/1", ui.statusRun.url, "as tsfunnel gave it");

        in = inputs(bs -> {
            bs.certProvisioning = true;
            bs.certProvisioningSince = 30_000L;
        });
        ui = MainUi.of(in);
        Check.eq("Tailscale connected · Let's Encrypt (still working · 70s)", ui.statusDetail,
                "a slow certificate shows how long it has taken");
        Check.eq("Let's Encrypt (usually 20–45s)…", MainUi.certWait("Let's Encrypt", 0L, 5000L),
                "one that has not started counting shows the usual time");
        Check.eq("Let's Encrypt (usually 20–45s · 12s)", MainUi.certWait("Let's Encrypt", 1000L, 13_500L),
                "one under a minute shows both");

        in = inputs(bs -> { });
        in.listenerConnected = false;
        ui = MainUi.of(in);
        Check.eq("Notification access is allowed, but Android has not connected the listener yet. Wait briefly; you do not need to enable it again.",
                ui.warningText, "a granted permission with a disconnected listener is not called disabled");
        in = inputs(bs -> { });
        in.accessConnected = false;
        ui = MainUi.of(in);
        Check.eq("Accessibility is allowed, but Android has not connected DroidPod's service yet. Wait briefly; you do not need to enable it again.",
                ui.warningText, "a granted accessibility permission with no binding is not called disabled");
    }

    private static void tailscaleStep() {
        MainUi ui = MainUi.of(inputs(bs -> bs.setupError = "Funnel is off"));
        Check.eq(MainUi.TODO, ui.tsState, "a setup error leaves the Tailscale step to do");
        Check.eq("Open Funnel Settings", ui.tsAction, "pointing at the Funnel settings");
        Check.eq(MainUi.DNS_SETTINGS_URL, ui.tsRun.url, "at the DNS page when control gave no link");
        Check.eq("Funnel setup required", ui.statusTitle, "and the banner names Funnel");

        MainUi.Inputs in = inputs(bs -> {
            bs.setupError = "HTTPS is off";
            bs.funnelHelpUrl = "https://login.tailscale.com/f/1";
        });
        ui = MainUi.of(in);
        Check.eq("https://login.tailscale.com/f/1", ui.tsRun.url, "control's own link is used when there is one");
        Check.that(ui.tsDesc.startsWith("HTTPS certificates are off."), "an HTTPS error is explained as one");

        in.tailnetOnly = true;
        ui = MainUi.of(in);
        Check.eq("Tailscale (Tailnet only)", ui.tsTitle, "Tailnet Only mode names the step for it");
        Check.eq(MainUi.Act.OPEN_WEB, ui.tsRun.act, "and opens the DNS settings");
        Check.eq("HTTPS setup required", ui.statusTitle, "under a banner that names HTTPS");

        ui = MainUi.of(inputs(bs -> bs.mcpUrl = "https://p.ts.net/mcp"));
        Check.eq(MainUi.WAITING, ui.tsState, "with a link but no listener the step waits");
        Check.eq("Opening Tailscale Funnel…", ui.tsSubProgress, "on Funnel");
        Check.eq("Tailscale connected", ui.tsSubDone, "after the connection");
    }

    private static void setup() {
        MainUi.Inputs in = inputs(bs -> { });
        in.setupCompletedOnce = false;
        in.accessOk = false;
        in.listenerOk = false;
        MainUi ui = MainUi.of(in);
        Check.that(ui.showFirstRunSetup && !ui.markSetupCompleted, "an unfinished first run shows the setup");
        Check.eq(1, ui.activeSetupIdx, "opened at the first step still to do");
        Check.that(ui.needRestricted, "with the restricted-settings help on Android 13 and later");
        Check.eq("Accessibility service is off.", ui.warningText, "and the warning names the first missing permission");
        Check.eq(MainUi.Act.SHOW_CHECKS, ui.warningRun.act, "with a way to the checks");

        in.manualSetupStep = 2;
        Check.eq(2, MainUi.of(in).activeSetupIdx, "a step unfolded by hand stays open while it is to do");
        in.manualSetupStep = 0;
        Check.eq(1, MainUi.of(in).activeSetupIdx, "but not once it is done");
        in.sdk = 32;
        Check.that(!MainUi.of(in).needRestricted, "before Android 13 there is no restricted-settings help");

        in = inputs(bs -> bs.funnelReady = true);
        in.setupCompletedOnce = false;
        in.manualSetupStep = 3;
        ui = MainUi.of(in);
        Check.that(ui.markSetupCompleted && !ui.showFirstRunSetup, "five of five completes the setup");
        Check.eq(-1, ui.manualSetupStep, "and folds the step that was open");
        Check.eq("5/5 ready · Show", ui.checksSummary, "with the checks folded away");

        in.batteryOk = false;
        ui = MainUi.of(in);
        Check.that(ui.markSetupCompleted && !ui.showFirstRunSetup, "a live server counts as set up even with a check missing");
        Check.eq(3, ui.manualSetupStep, "and leaves the open step alone");
        Check.eq("4/5 ready · Hide", ui.checksSummary, "with the checks shown");
    }

    private static void cards() {
        MainUi.Inputs in = inputs(bs -> {
            bs.pairingLockedUntilElapsed = 100_000L + 61_000L;
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3 * 86400L;
            bs.clientCount = 1;
            bs.clientNames = "Claude";
            bs.webhookLast = "Delivered";
            bs.webhookLastOk = false;
        });
        in.webhookConfigured = true;
        MainUi ui = MainUi.of(in);
        Check.eq("123 456", ui.codeText, "the pairing code is shown in two halves");
        Check.eq("Pairing is locked for 2 minutes after wrong codes. If that was not you, someone else is guessing.",
                ui.pairingLockText, "a lock shows the minutes left, rounded up");
        Check.eq("Tailscale key expires in 3 days. Disable key expiry in the admin console.", ui.warningText,
                "a key about to expire warns with the days left");
        Check.eq(MainUi.MACHINES_SETTINGS_URL, ui.warningRun.url, "and links the machines page");
        Check.eq("1 connected · Claude", ui.clientsText, "clients are counted and named");
        Check.that(ui.canRevoke && !ui.hasUrl, "they can be revoked; there is no address to copy yet");
        Check.eq("On", ui.webhookBadge, "a configured webhook is on");
        Check.that("Delivered".equals(ui.webhookLine) && ui.webhookLineTone == MainUi.Tone.AMBER,
                "and a failed delivery shows in amber");

        in.paused = true;
        in.webhookTesting = true;
        ui = MainUi.of(in);
        Check.eq("Paused", ui.webhookBadge, "a pause shows on the webhook badge");
        Check.that("Sending test…".equals(ui.webhookLine) && !ui.webhookTestEnabled, "a running test holds the button");

        in = inputs(bs -> bs.pairingLockedUntilElapsed = 100_000L + 30_000L);
        ui = MainUi.of(in);
        Check.that(ui.pairingLockText.startsWith("Pairing is locked for less than a minute"), "a short lock says so");
        Check.eq("Off", ui.webhookBadge, "no webhook is off");
        in.elapsedNow = 200_000L;
        Check.eq(null, MainUi.of(in).pairingLockText, "a lock that has run out is not shown");
    }

    private static void localized() {
        java.io.File koFile = new java.io.File(UiStrings.XmlLoader.locateResDir(), "values-ko/strings.xml");
        UiStrings ko = UiStrings.XmlLoader.load(koFile, UiStrings.english());

        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.clientCount = 2;
            bs.mcpUrl = "https://droidpod.green-fox.ts.net/mcp";
        });
        in.strings = ko;
        MainUi ui = MainUi.of(in);
        Check.eq("실행 중 · Public Funnel", ui.statusTitle, "Korean banner title renders from strings.xml");
        Check.eq("클라이언트 2개 · TLS 활성", ui.statusDetail, "Korean plurals and formatting work");
        Check.eq("일시정지", ui.statusAction, "Korean action label");
        Check.eq("기기     droidpod\nTailnet  green-fox", ui.connectionNames, "quoted spacing is preserved in Korean");

        // Background kill notices stay English in BridgeState (for MCP phone_status)
        // and are localized only when rendered in the UI or notifications.
        MainUi.Inputs bgIn = inputs(bs -> {
            bs.funnelReady = true;
            bs.recentBackgroundKillNotice = BridgeState.BG_KILL_LOW_MEMORY;
        });
        bgIn.strings = ko;
        Check.eq("메모리 부족으로 Android가 DroidPod를 중지했습니다. 배터리 사용을 제한 없음으로 유지하세요.",
                MainUi.of(bgIn).warningText, "Korean UI localizes standard background-kill notice");
        Check.eq(BridgeState.BG_KILL_LOW_MEMORY,
                StatusIssues.collect(bgIn.st, true, true, true, true, NOW).get(0).userAction,
                "phone_status issue keeps English text regardless of UI locale");

        Alerts.Alert alert = Alerts.pick(BridgeState.update(bs -> {
            reset(bs);
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3 * 86400L;
        }), true, true, NOW, ko);
        Check.eq("Tailscale 키 곧 만료", alert.title, "Korean alert title");
        Check.eq("3일 후 만료됩니다. Tailscale 관리 콘솔에서 키 만료를 해제하세요.", alert.body, "Korean alert plural body");
    }
}
