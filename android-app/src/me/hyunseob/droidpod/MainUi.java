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
        boolean listenerOk;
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
        ui.tsTitle = tailnetOnly ? "Tailscale (Tailnet only)" : "Tailscale & Funnel";
        if (live) {
            ui.tsState = DONE;
        } else if (needsLogin) {
            ui.tsState = TODO;
            ui.tsDesc = "Sign in to add this device to your Tailscale tailnet.";
            ui.tsAction = "Open Tailscale Login";
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, authUrl);
        } else if (needsFunnel && tailnetOnly) {
            ui.tsState = TODO;
            ui.tsDesc = "Enable MagicDNS and HTTPS certificates in the Tailscale admin console.";
            ui.tsAction = "Open DNS Settings";
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_WEB, DNS_SETTINGS_URL);
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.tsState = TODO;
            ui.tsDesc = setupError.contains("HTTPS")
                    ? "HTTPS certificates are off. Enable HTTPS and Funnel in the Tailscale admin console."
                    : "Funnel is not enabled for this node yet. Allow it in the Tailscale admin console.";
            ui.tsAction = "Open Funnel Settings";
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, target);
        } else {
            ui.tsState = WAITING;
            if (st.certProvisioning) {
                ui.tsSubDone = "Tailscale connected";
                ui.tsSubProgress = certWait("Issuing HTTPS certificate via Let's Encrypt",
                        st.certProvisioningSince, in.elapsedNow);
            } else if (!st.mcpUrl.isEmpty()) {
                ui.tsSubDone = "Tailscale connected";
                ui.tsSubProgress = tailnetOnly ? "Starting Tailnet-only HTTPS listener…" : "Opening Tailscale Funnel…";
            } else {
                ui.tsSubProgress = "Connecting to Tailscale…";
            }
        }

        // First-Run Setup focus step
        ui.activeSetupIdx = (manualSetupStep >= 0 && manualSetupStep < 5 && !flags[manualSetupStep])
                ? manualSetupStep : firstTodo;
        ui.needRestricted = in.sdk >= 33 && (!accessOk || !listenerOk);

        // ---- Home Hero Banner
        int clients = st.clientCount;
        String names = st.clientNames;
        String modeLabel = tailnetOnly ? "Tailnet Only" : "Public Funnel";
        if (paused && !needsLogin && !needsFunnel) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = "Paused";
            ui.statusDetail = "Remote access and webhooks are off until you resume.";
            ui.statusButton("Resume", true, new Action(Act.TOGGLE_PAUSE));
        } else if (live && !st.tsOnline) {
            ui.banner(Tone.AMBER, true, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = "Reconnecting…";
            ui.statusDetail = "Tailscale connection interrupted. Reconnecting automatically.";
            ui.statusButton("Pause", false, new Action(Act.TOGGLE_PAUSE));
        } else if (live) {
            ui.banner(Tone.GREEN, false, Tone.GREEN, Tone.GREEN);
            ui.statusTitle = "Live · " + modeLabel;
            String clientSummary = clients < 0 ? "Checking clients…"
                    : (clients == 0 ? "No clients paired yet" : clients + (clients == 1 ? " client" : " clients"));
            ui.statusDetail = clientSummary + " · TLS active";
            ui.statusButton("Pause", false, new Action(Act.TOGGLE_PAUSE));
        } else if (needsLogin) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = st.tsKeyExpired ? "Tailscale key expired" : "Tailscale login required";
            ui.statusDetail = st.tsKeyExpired
                    ? "Sign in again and disable key expiry in the Tailscale admin console."
                    : "Sign in to connect this device to your tailnet.";
            ui.statusButton("Sign In", true, new Action(Act.OPEN_TAILSCALE, authUrl));
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = tailnetOnly ? "HTTPS setup required" : "Funnel setup required";
            ui.statusDetail = st.lastStatus;
            ui.statusButton("Configure", true, new Action(Act.OPEN_TAILSCALE, target));
        } else if (st.certProvisioning) {
            ui.banner(Tone.PLAIN, true, Tone.GREEN, Tone.PLAIN);
            ui.statusTitle = "Issuing HTTPS certificate…";
            ui.statusDetail = "Tailscale connected · "
                    + certWait("Let's Encrypt", st.certProvisioningSince, in.elapsedNow);
            ui.statusButton(paused ? "Resume" : "Pause", paused, new Action(Act.TOGGLE_PAUSE));
        } else {
            ui.banner(Tone.PLAIN, true, Tone.DIM, Tone.PLAIN);
            ui.statusTitle = !st.mcpUrl.isEmpty() ? "Starting listener…" : "Connecting to Tailscale…";
            ui.statusDetail = st.lastStatus;
            ui.statusButton(paused ? "Resume" : "Pause", paused, new Action(Act.TOGGLE_PAUSE));
        }

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        int missingLocal = (notifOk ? 0 : 1) + (accessOk ? 0 : 1) + (listenerOk ? 0 : 1) + (batteryOk ? 0 : 1);
        if (missingLocal > 0) {
            ui.warningVisible = true;
            ui.warningText = !accessOk ? "Accessibility service is off."
                    : !listenerOk ? "Notification access is off."
                    : !notifOk ? "Notifications are disabled."
                    : "Battery optimization is restricting background use.";
            ui.warningAction = "Fix";
            ui.warningRun = new Action(Act.SHOW_CHECKS);
        } else if (!st.tsKeyExpired && st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, in.nowSeconds);
            ui.warningVisible = true;
            ui.warningText = (days <= 1 ? "Tailscale key expires within 24 hours."
                    : "Tailscale key expires in " + days + " days.")
                    + " Disable key expiry in the admin console.";
            ui.warningAction = "Console";
            ui.warningRun = new Action(Act.OPEN_WEB, MACHINES_SETTINGS_URL);
        } else if (!st.recentBackgroundKillNotice.isEmpty()) {
            ui.warningVisible = true;
            ui.warningText = st.recentBackgroundKillNotice;
            ui.warningAction = "Dismiss";
            ui.warningRun = new Action(Act.DISMISS_KILL_NOTICE);
        }

        // Home Connect & Access cards
        String code = in.pairingCode;
        ui.codeText = code.substring(0, 3) + " " + code.substring(3);
        long lockMs = st.pairingLockedUntilElapsed <= 0L ? 0L
                : Math.max(0L, st.pairingLockedUntilElapsed - in.elapsedNow);
        if (lockMs > 0) {
            long minutes = (lockMs + 59_999L) / 60_000L;
            String left = lockMs < 60_000L ? "less than a minute" : minutes == 1 ? "1 minute" : minutes + " minutes";
            ui.pairingLockText = "Pairing is locked for " + left
                    + " after wrong codes. If that was not you, someone else is guessing.";
        }

        String url = st.mcpUrl;
        ui.hasUrl = !url.isEmpty();
        ui.urlText = ui.hasUrl ? url : "Appears once Tailscale is connected";

        if (live && st.tsOnline && !paused && ui.hasUrl) {
            Matcher address = MCP_ADDRESS.matcher(url);
            if (address.matches()) {
                ui.connectionNames = "Device   " + address.group(1) + "\nTailnet  " + address.group(2);
            }
            if (lockMs == 0) {
                ui.setupPrompt = "Help me connect my Android phone via DroidPod at " + url
                        + " using Streamable HTTP and OAuth. "
                        + (tailnetOnly ? "The MCP client must be on my tailnet. " : "")
                        + "If you handle OAuth directly, use RFC 8628 Device Flow when advertised. Register for urn:ietf:params:oauth:grant-type:device_code and request phone:read without a localhost callback. "
                        + "Show me the request code and verification link, keep tokens private and poll for approval. "
                        + "If you cannot add a remote MCP server, guide me through connector settings. "
                        + "I will enter the pairing code only on the DroidPod consent page. "
                        + "Once authorized, call phone_status and report any setup issues.";
            }
            if (clients > 0) {
                ui.firstPrompt = "Call phone_status to check my Android phone. Based on my goals, suggest "
                        + "three useful tasks you can do with it. Offer a Calculator demo. Wait for me to choose.";
            }
            ui.agentHint = clients > 0
                    ? "Paste the first prompt into a paired agent to check the connection and get ideas."
                    : tailnetOnly ? "Use a client on your tailnet. Cloud agents need Public Funnel in Settings."
                    : "Paste the setup prompt into Muse, Grok Bot or another agent. If needed, add the MCP URL in connector settings.";
        }

        List<BridgeState.ConnectedClient> clientList = st.connectedClients;
        if (clients < 0) {
            ui.clientsText = "Checking…";
        } else if (clients == 0) {
            ui.clientsText = "None paired yet";
        } else if (!clientList.isEmpty()) {
            ui.clientsText = clients + " connected";
        } else {
            ui.clientsText = clients + " connected" + (names.isEmpty() ? "" : " · " + names);
        }
        ui.canRevoke = clients > 0;
        ui.clientList = clientList;
        ui.guardOn = in.guardOn;
        ui.overlayOn = in.overlayOn;

        // ---- Settings views
        ui.webhook(in.webhookConfigured, paused, in.webhookTesting, st.webhookLast, st.webhookLastOk);

        ui.showChecks = in.checksExpanded || done < 5;
        ui.checksSummary = (done == 5 ? "5/5 ready" : done + "/5 ready") + (ui.showChecks ? " · Hide" : " · Show");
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

    private void webhook(boolean configured, boolean paused, boolean testing, String last, boolean lastOk) {
        webhookBadge = !configured ? "Off" : (paused ? "Paused" : "On");
        webhookBadgeTone = !configured ? Tone.DIM : (paused ? Tone.AMBER : Tone.GREEN);

        webhookLineTone = Tone.DIM;
        if (testing) {
            webhookLine = "Sending test…";
        } else if (!configured) {
            webhookLine = "Off. Add a URL to push new notifications as they arrive.";
        } else if (last.isEmpty()) {
            webhookLine = paused ? "Paused. Notifications are not pushed until you resume."
                    : "Active. No notifications sent yet.";
        } else {
            webhookLine = paused ? "Paused · " + last : last;
            webhookLineTone = lastOk ? Tone.GREEN : Tone.AMBER;
        }
        webhookTestEnabled = !testing;
    }

    /** How long the certificate has been on its way, for a line that starts with prefix. */
    static String certWait(String prefix, long since, long elapsedNow) {
        long sec = since > 0L ? Math.max(0L, (elapsedNow - since) / 1000L) : 0L;
        if (sec >= 60L) {
            return prefix + " (still working · " + sec + "s)";
        }
        return sec > 0L
                ? prefix + " (usually 20–45s · " + sec + "s)"
                : prefix + " (usually 20–45s)…";
    }
}
