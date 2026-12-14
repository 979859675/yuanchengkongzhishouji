package me.hyunseob.droidpod;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the main screen shows for one state of the app, worked out without
 * touching a view. MainActivity reads the inputs, asks {@link #of}, and
 * draws the answer; nothing here reads a preference, the clock or a view.
 */
final class MainUi {
    static final int DONE = 0;
    static final int TODO = 1;
    static final int WAITING = 2;

    static final int TAB_HOME = 0;
    static final int TAB_SETTINGS = 1;

    /** Where MagicDNS and HTTPS certificates are switched on; also the fallback when control gave no Funnel link. */
    static final String DNS_SETTINGS_URL = "https://login.tailscale.com/admin/dns";
    /** Where node key expiry can be disabled in the Tailscale admin console. */
    static final String MACHINES_SETTINGS_URL = "https://login.tailscale.com/admin/machines";

    /** A colour by its role. MainActivity owns the palette. */
    enum Tone { GREEN, AMBER, PLAIN, DIM }

    /** What a tap does. */
    enum Act {
        /** Pause or resume. */
        TOGGLE_PAUSE,
        /** Open {@link Action#url}, a link that came from tsfunnel, after the check every such link gets. */
        OPEN_TAILSCALE,
        /** Open {@link Action#url}, a link written into the app. */
        OPEN_WEB,
        /** Go to Settings with the system checks unfolded. */
        SHOW_CHECKS,
        /** Clear the notice that Android stopped the app in the background. */
        DISMISS_KILL_NOTICE
    }

    static final class Action {
        final Act act;
        final String url;

        Action(Act act, String url) {
            this.act = act;
            this.url = url;
        }

        Action(Act act) {
            this(act, null);
        }
    }

    /** Everything one pass over the screen depends on, read once by MainActivity. */
    static final class Inputs {
        /** One snapshot for the whole pass, so the screen never mixes two states. */
        BridgeState st;
        boolean tailnetOnly;
        boolean paused;
        boolean notifOk;
        boolean accessOk;
        boolean accessConnected;
        boolean listenerOk;
        boolean listenerConnected;
        boolean batteryOk;
        boolean setupCompletedOnce;
        int activeTab;
        int manualSetupStep;
        boolean checksExpanded;
        int sdk;
        /** SystemClock.elapsedRealtime() at the start of the pass. */
        long elapsedNow;
        /** System.currentTimeMillis() / 1000 at the start of the pass. */
        long nowSeconds;
        String pairingCode;
        boolean guardOn;
        boolean overlayOn;
        boolean webhookConfigured;
        boolean webhookTesting;
        /** Localized strings; null falls back to English strings.xml (plain-JVM tests). */
        UiStrings strings;
    }

    // ---- What the pass changes, besides the views

    /** The first-run setup has now been finished once: remember it. */
    boolean markSetupCompleted;
    /** The step the user unfolded by hand, after this pass: -1 once setup is complete. */
    int manualSetupStep;

    // ---- Tabs and the first-run setup

    int activeTab;
    boolean showFirstRunSetup;
    boolean tailnetOnly;
    boolean live;
    boolean paused;
    boolean notifOk;
    boolean accessOk;
    boolean listenerOk;
    boolean batteryOk;
    int done;
    int activeSetupIdx;
    boolean needRestricted;

    // ---- The Tailscale step, shown by the first-run setup and by the system checks

    String tsTitle;
    int tsState;
    String tsDesc;
    String tsAction;
    boolean tsPrimary;
    Action tsRun;
    String tsSubDone;
    String tsSubProgress;

    // ---- Home: the status banner

    Tone bannerTone;
    boolean spinning;
    Tone indicatorTone;
    Tone titleTone;
    String statusTitle;
    String statusDetail;
    String statusAction;
    boolean statusPrimary;
    Action statusRun;

    // ---- Home: the warning under the banner

    boolean warningVisible;
    String warningText;
    String warningAction;
    Action warningRun;

    // ---- Home: pairing, address and clients

    String codeText;
    /** Null while pairing is not locked. */
    String pairingLockText;
    String urlText;
    // Match only addresses the desktop helper can reproduce exactly.
    private static final String LABEL = "([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)";
    private static final Pattern MCP_ADDRESS = Pattern.compile(
            "https://" + LABEL + "\\." + LABEL + "\\.ts\\.net/mcp");
    String connectionNames;
    boolean hasUrl;
    String agentHint;
    String setupPrompt;
    String firstPrompt;
    String clientsText;
    boolean canRevoke;
    List<BridgeState.ConnectedClient> clientList;
    boolean guardOn;
    boolean overlayOn;

    // ---- Settings

    String webhookBadge;
    Tone webhookBadgeTone;
    String webhookLine;
    Tone webhookLineTone;
    boolean webhookTestEnabled;
    boolean showChecks;
    String checksSummary;
    Tone checksTone;

    private MainUi() {
    }

    static MainUi of(Inputs in) {
        MainUi ui = new MainUi();
        UiStrings s = in.strings != null ? in.strings : UiStrings.english();
        BridgeState st = in.st;
        String authUrl = st.authUrl;
        String setupError = st.setupError;
        boolean tailnetOnly = in.tailnetOnly;
        boolean live = st.funnelReady;
        boolean needsLogin = !live && !authUrl.isEmpty();
        boolean needsFunnel = !live && !needsLogin && !setupError.isEmpty();
        boolean paused = in.paused;

        boolean notifOk = in.notifOk;
        boolean accessOk = in.accessOk;
        boolean listenerOk = in.listenerOk;
        boolean batteryOk = in.batteryOk;

        boolean[] flags = {notifOk, accessOk, listenerOk, batteryOk, live};
        int done = 0;
        int firstTodo = -1;
        for (int i = 0; i < flags.length; i++) {
            if (flags[i]) done++;
            else if (firstTodo < 0) firstTodo = i;
        }

        boolean setupCompletedOnce = in.setupCompletedOnce;
        int manualSetupStep = in.manualSetupStep;
        if (done == 5 && !setupCompletedOnce) {
            ui.markSetupCompleted = true;
            setupCompletedOnce = true;
            manualSetupStep = -1;
        }
        // If already live on an upgraded install, treat setup as completed once.
        if (live && !setupCompletedOnce) {
            ui.markSetupCompleted = true;
            setupCompletedOnce = true;
        }
        ui.manualSetupStep = manualSetupStep;

        ui.activeTab = in.activeTab;
        ui.showFirstRunSetup = in.activeTab == TAB_HOME && !setupCompletedOnce && done < 5;
        ui.tailnetOnly = tailnetOnly;
        ui.live = live;
        ui.paused = paused;
        ui.notifOk = notifOk;
        ui.accessOk = accessOk;
        ui.listenerOk = listenerOk;
        ui.batteryOk = batteryOk;
        ui.done = done;

        // ---- The Tailscale step (used by both First-Run Setup and Settings System Checks)
        ui.tsTitle = s.get(tailnetOnly ? UiStrings.Key.TS_STEP_TITLE_TAILNET : UiStrings.Key.TS_STEP_TITLE_FUNNEL);
        if (live) {
            ui.tsState = DONE;
        } else if (needsLogin) {
            ui.tsState = TODO;
            ui.tsDesc = s.get(UiStrings.Key.TS_STEP_LOGIN_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_LOGIN_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, authUrl);
        } else if (needsFunnel && tailnetOnly) {
            ui.tsState = TODO;
            ui.tsDesc = s.get(UiStrings.Key.TS_STEP_TAILNET_DNS_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_TAILNET_DNS_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_WEB, DNS_SETTINGS_URL);
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.tsState = TODO;
            ui.tsDesc = s.get(setupError.contains("HTTPS")
                    ? UiStrings.Key.TS_STEP_HTTPS_DESC
                    : UiStrings.Key.TS_STEP_FUNNEL_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_FUNNEL_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, target);
        } else {
            ui.tsState = WAITING;
            if (st.certProvisioning) {
                ui.tsSubDone = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTED);
                ui.tsSubProgress = certWait(s.get(UiStrings.Key.TS_STEP_SUB_CERT_PREFIX),
                        st.certProvisioningSince, in.elapsedNow, s);
            } else if (!st.mcpUrl.isEmpty()) {
                ui.tsSubDone = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTED);
                ui.tsSubProgress = s.get(tailnetOnly
                        ? UiStrings.Key.TS_STEP_SUB_STARTING_TAILNET
                        : UiStrings.Key.TS_STEP_SUB_OPENING_FUNNEL);
            } else {
                ui.tsSubProgress = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTING);
            }
        }

        // First-Run Setup focus step
        ui.activeSetupIdx = (manualSetupStep >= 0 && manualSetupStep < 5 && !flags[manualSetupStep])
                ? manualSetupStep : firstTodo;
        ui.needRestricted = in.sdk >= 33 && (!accessOk || !listenerOk);

        // ---- Home Hero Banner
        int clients = st.clientCount;
        String names = st.clientNames;
        String modeLabel = s.get(tailnetOnly ? UiStrings.Key.MODE_TAILNET_ONLY : UiStrings.Key.MODE_PUBLIC_FUNNEL);
        String lastStatus = "Starting…".equals(st.lastStatus) ? s.get(UiStrings.Key.STATUS_STARTING) : st.lastStatus;
        if (paused && !needsLogin && !needsFunnel) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_PAUSED_TITLE);
            ui.statusDetail = s.get(UiStrings.Key.BANNER_PAUSED_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_RESUME), true, new Action(Act.TOGGLE_PAUSE));
        } else if (live && !st.tsOnline) {
            ui.banner(Tone.AMBER, true, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_RECONNECTING_TITLE);
            ui.statusDetail = s.get(UiStrings.Key.BANNER_RECONNECTING_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_PAUSE), false, new Action(Act.TOGGLE_PAUSE));
        } else if (live) {
            ui.banner(Tone.GREEN, false, Tone.GREEN, Tone.GREEN);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_LIVE_TITLE, modeLabel);
            String clientSummary = clients < 0 ? s.get(UiStrings.Key.BANNER_CLIENTS_CHECKING)
                    : (clients == 0 ? s.get(UiStrings.Key.BANNER_CLIENTS_NONE)
                            : s.plural(UiStrings.PluralKey.BANNER_CLIENTS_COUNT, clients, clients));
            ui.statusDetail = s.get(UiStrings.Key.BANNER_LIVE_DETAIL, clientSummary);
            ui.statusButton(s.get(UiStrings.Key.ACTION_PAUSE), false, new Action(Act.TOGGLE_PAUSE));
        } else if (needsLogin) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(st.tsKeyExpired
                    ? UiStrings.Key.BANNER_KEY_EXPIRED_TITLE
                    : UiStrings.Key.BANNER_LOGIN_TITLE);
            ui.statusDetail = s.get(st.tsKeyExpired
                    ? UiStrings.Key.BANNER_KEY_EXPIRED_DETAIL
                    : UiStrings.Key.BANNER_LOGIN_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_SIGN_IN), true, new Action(Act.OPEN_TAILSCALE, authUrl));
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(tailnetOnly
                    ? UiStrings.Key.BANNER_HTTPS_SETUP_TITLE
                    : UiStrings.Key.BANNER_FUNNEL_SETUP_TITLE);
            ui.statusDetail = lastStatus;
            ui.statusButton(s.get(UiStrings.Key.ACTION_CONFIGURE), true, new Action(Act.OPEN_TAILSCALE, target));
        } else if (st.certProvisioning) {
            ui.banner(Tone.PLAIN, true, Tone.GREEN, Tone.PLAIN);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_CERT_TITLE);
            ui.statusDetail = s.get(UiStrings.Key.BANNER_CERT_DETAIL,
                    certWait("Let's Encrypt", st.certProvisioningSince, in.elapsedNow, s));
            ui.statusButton(s.get(paused ? UiStrings.Key.ACTION_RESUME : UiStrings.Key.ACTION_PAUSE),
                    paused, new Action(Act.TOGGLE_PAUSE));
        } else {
            ui.banner(Tone.PLAIN, true, Tone.DIM, Tone.PLAIN);
            ui.statusTitle = s.get(!st.mcpUrl.isEmpty()
                    ? UiStrings.Key.BANNER_STARTING_LISTENER_TITLE
                    : UiStrings.Key.BANNER_CONNECTING_TITLE);
            ui.statusDetail = lastStatus;
            ui.statusButton(s.get(paused ? UiStrings.Key.ACTION_RESUME : UiStrings.Key.ACTION_PAUSE),
                    paused, new Action(Act.TOGGLE_PAUSE));
        }

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        int missingLocal = (notifOk ? 0 : 1) + (accessOk ? 0 : 1) + (listenerOk ? 0 : 1) + (batteryOk ? 0 : 1);
        if (missingLocal > 0) {
            ui.warningVisible = true;
            ui.warningText = s.get(!accessOk ? UiStrings.Key.WARNING_ACCESSIBILITY_OFF
                    : !listenerOk ? UiStrings.Key.WARNING_NOTIFICATION_ACCESS_OFF
                    : !notifOk ? UiStrings.Key.WARNING_NOTIFICATIONS_OFF
                    : UiStrings.Key.WARNING_BATTERY_RESTRICTED);
            ui.warningAction = s.get(UiStrings.Key.ACTION_FIX);
            ui.warningRun = new Action(Act.SHOW_CHECKS);
        } else if (!st.tsKeyExpired && st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, in.nowSeconds);
            ui.warningVisible = true;
            ui.warningText = days <= 1
                    ? s.get(UiStrings.Key.WARNING_KEY_EXPIRES_24H)
                    : s.plural(UiStrings.PluralKey.WARNING_KEY_EXPIRES_DAYS, days, days);
            ui.warningAction = s.get(UiStrings.Key.ACTION_CONSOLE);
            ui.warningRun = new Action(Act.OPEN_WEB, MACHINES_SETTINGS_URL);
        } else if (!in.accessConnected) {
            ui.warningVisible = true;
            ui.warningText = s.get(UiStrings.Key.WARNING_ACCESSIBILITY_RECONNECTING);
            ui.warningAction = s.get(UiStrings.Key.ACTION_FIX);
            ui.warningRun = new Action(Act.SHOW_CHECKS);
        } else if (!in.listenerConnected) {
            ui.warningVisible = true;
            ui.warningText = s.get(UiStrings.Key.WARNING_NOTIFICATION_LISTENER_RECONNECTING);
            ui.warningAction = s.get(UiStrings.Key.ACTION_FIX);
            ui.warningRun = new Action(Act.SHOW_CHECKS);
        } else if (!st.recentBackgroundKillNotice.isEmpty()) {
            ui.warningVisible = true;
            ui.warningText = UiStrings.XmlLoader.localizeBgKillNotice(st.recentBackgroundKillNotice, s);
            ui.warningAction = s.get(UiStrings.Key.ACTION_DISMISS);
            ui.warningRun = new Action(Act.DISMISS_KILL_NOTICE);
        }

        // Home Connect & Access cards
        String code = in.pairingCode;
        ui.codeText = code.substring(0, 3) + " " + code.substring(3);
        long lockMs = st.pairingLockedUntilElapsed <= 0L ? 0L
                : Math.max(0L, st.pairingLockedUntilElapsed - in.elapsedNow);
        if (lockMs > 0) {
            if (lockMs < 60_000L) {
                ui.pairingLockText = s.get(UiStrings.Key.PAIRING_LOCK_LESS_THAN_MINUTE);
            } else {
                int minutes = (int) ((lockMs + 59_999L) / 60_000L);
                ui.pairingLockText = s.plural(UiStrings.PluralKey.PAIRING_LOCK_MINUTES, minutes, minutes);
            }
        }

        String url = st.mcpUrl;
        ui.hasUrl = !url.isEmpty();
        ui.urlText = ui.hasUrl ? url : s.get(UiStrings.Key.MCP_URL_PLACEHOLDER);

        if (live && st.tsOnline && !paused && ui.hasUrl) {
            Matcher address = MCP_ADDRESS.matcher(url);
            if (address.matches()) {
                ui.connectionNames = s.get(UiStrings.Key.CONNECTION_NAMES_FORMAT, address.group(1), address.group(2));
            }
            if (lockMs == 0) {
                ui.setupPrompt = s.get(tailnetOnly
                        ? UiStrings.Key.PROMPT_SETUP_TAILNET
                        : UiStrings.Key.PROMPT_SETUP_FUNNEL, url);
            }
            if (clients > 0) {
                ui.firstPrompt = s.get(UiStrings.Key.PROMPT_FIRST);
            }
            ui.agentHint = s.get(clients > 0 ? UiStrings.Key.AGENT_HINT_PAIRED
                    : tailnetOnly ? UiStrings.Key.AGENT_HINT_TAILNET
                    : UiStrings.Key.AGENT_HINT_FUNNEL);
        }

        List<BridgeState.ConnectedClient> clientList = st.connectedClients;
        if (clients < 0) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CHECKING);
        } else if (clients == 0) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_NONE);
        } else if (!clientList.isEmpty() || names.isEmpty()) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CONNECTED_COUNT, clients);
        } else {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CONNECTED_WITH_NAMES, clients, names);
        }
        ui.canRevoke = clients > 0;
        ui.clientList = clientList;
        ui.guardOn = in.guardOn;
        ui.overlayOn = in.overlayOn;

        // ---- Settings views
        ui.webhook(in.webhookConfigured, paused, in.webhookTesting, st.webhookLast, st.webhookLastOk, s);

        ui.showChecks = in.checksExpanded || done < 5;
        ui.checksSummary = s.get(ui.showChecks ? UiStrings.Key.CHECKS_SUMMARY_HIDE : UiStrings.Key.CHECKS_SUMMARY_SHOW,
                done);
        ui.checksTone = done == 5 ? Tone.GREEN : Tone.AMBER;
        return ui;
    }

    private void banner(Tone banner, boolean spinning, Tone indicator, Tone title) {
        this.bannerTone = banner;
        this.spinning = spinning;
        this.indicatorTone = indicator;
        this.titleTone = title;
    }

    private void statusButton(String label, boolean primary, Action run) {
        this.statusAction = label;
        this.statusPrimary = primary;
        this.statusRun = run;
    }

    private void webhook(boolean configured, boolean paused, boolean testing, String last, boolean lastOk, UiStrings s) {
        webhookBadge = s.get(!configured ? UiStrings.Key.WEBHOOK_BADGE_OFF
                : (paused ? UiStrings.Key.WEBHOOK_BADGE_PAUSED : UiStrings.Key.WEBHOOK_BADGE_ON));
        webhookBadgeTone = !configured ? Tone.DIM : (paused ? Tone.AMBER : Tone.GREEN);

        webhookLineTone = Tone.DIM;
        if (testing) {
            webhookLine = s.get(UiStrings.Key.WEBHOOK_STATUS_TESTING);
        } else if (!configured) {
            webhookLine = s.get(UiStrings.Key.WEBHOOK_STATUS_OFF);
        } else if (last.isEmpty()) {
            webhookLine = s.get(paused ? UiStrings.Key.WEBHOOK_STATUS_PAUSED_IDLE : UiStrings.Key.WEBHOOK_STATUS_ACTIVE_IDLE);
        } else {
            webhookLine = paused ? s.get(UiStrings.Key.WEBHOOK_STATUS_PAUSED_LAST, last) : last;
            webhookLineTone = lastOk ? Tone.GREEN : Tone.AMBER;
        }
        webhookTestEnabled = !testing;
    }

    /** How long the certificate has been on its way, for a line that starts with prefix. */
    static String certWait(String prefix, long since, long elapsedNow) {
        return certWait(prefix, since, elapsedNow, UiStrings.english());
    }

    static String certWait(String prefix, long since, long elapsedNow, UiStrings s) {
        long sec = since > 0L ? Math.max(0L, (elapsedNow - since) / 1000L) : 0L;
        if (sec >= 60L) {
            return s.get(UiStrings.Key.CERT_WAIT_SLOW, prefix, sec);
        }
        return sec > 0L
                ? s.get(UiStrings.Key.CERT_WAIT_ELAPSED, prefix, sec)
                : s.get(UiStrings.Key.CERT_WAIT_INITIAL, prefix);
    }
}
