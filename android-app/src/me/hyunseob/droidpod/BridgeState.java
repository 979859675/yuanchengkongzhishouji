package me.hyunseob.droidpod;

import java.util.Collections;
import java.util.List;

/**
 * What the app knows about its own server right now: the link, Tailscale's
 * health, the paired clients, the host's restrictions.
 *
 * <p>The service writes it from several threads (tsfunnel's event reader, the
 * control poller, the main thread) and the activity and the accessibility
 * service read it. It is therefore one immutable value that is replaced as a
 * whole: a reader takes {@link #get} once and sees fields that belong
 * together, and a writer changes several fields in one {@link #update}, which
 * no other writer can interleave with. Do not add a mutable static field to
 * {@code BridgeService} for state that another class reads; add it here.
 * Plain Java, so it runs in the JVM tests.
 */
final class BridgeState {
    /** One paired OAuth client reported by tsfunnel's control status. */
    static final class ConnectedClient {
        final String clientId;
        final String clientName;
        final long createdAt;

        ConnectedClient(String clientId, String clientName, long createdAt) {
            this.clientId = clientId;
            this.clientName = clientName;
            this.createdAt = createdAt;
        }
    }

    static final String BG_KILL_LOW_MEMORY =
            "Android stopped DroidPod due to low memory. Keep battery usage Unrestricted.";
    static final String BG_KILL_GENERIC =
            "Android stopped DroidPod in the background earlier. Check battery and autostart settings.";

    final boolean funnelReady;
    final String mcpUrl;
    final String authUrl;
    final String lastStatus;
    /** Non-empty while tsnet reports that Funnel, MagicDNS or HTTPS is not enabled for this tailnet. */
    final String setupError;
    /** Tailscale admin link that enables Funnel for this node, when control offers one. */
    final String funnelHelpUrl;
    final boolean certProvisioning;
    /** SystemClock.elapsedRealtime() when the current ACME certificate request started, or 0. */
    final long certProvisioningSince;
    /** True while a BridgeService instance is alive in this process. */
    final boolean serviceRunning;
    /** Live Tailscale health reported by tsfunnel's watchdog. */
    final boolean tsOnline;
    final String tsBackendState;
    final boolean tsKeyExpired;
    /** Unix seconds when the Tailscale node key expires, or 0 if expiry is disabled. */
    final long tsKeyExpiryAt;
    final boolean tsKeyExpiringSoon;
    /** Host power / background data restrictions that can break always-on connectivity. */
    final boolean powerSaveMode;
    final boolean backgroundDataRestricted;
    /** Non-empty when Android's exit history shows an unexpected background kill since last check. */
    final String recentBackgroundKillNotice;
    /** Clients holding a token, as last reported by tsfunnel; -1 while it cannot be asked. */
    final int clientCount;
    /** Display names of those clients, comma separated. */
    final String clientNames;
    /** Paired clients as last reported by tsfunnel. Never modified once it is here. */
    final List<ConnectedClient> connectedClients;
    /** When the pairing lockout ends, in SystemClock.elapsedRealtime() time, or 0 while pairing is open. Wrong codes on the consent page lock pairing for everyone, so the app shows it and offers to lift it. */
    final long pairingLockedUntilElapsed;
    /** Wrong pairing codes tsfunnel is counting at the moment. */
    final int pairingFailures;
    /** The last webhook delivery in words, for the app's status line; empty before the first one. */
    final String webhookLast;
    final boolean webhookLastOk;

    private BridgeState(Editor e) {
        funnelReady = e.funnelReady;
        mcpUrl = e.mcpUrl;
        authUrl = e.authUrl;
        lastStatus = e.lastStatus;
        setupError = e.setupError;
        funnelHelpUrl = e.funnelHelpUrl;
        certProvisioning = e.certProvisioning;
        certProvisioningSince = e.certProvisioningSince;
        serviceRunning = e.serviceRunning;
        tsOnline = e.tsOnline;
        tsBackendState = e.tsBackendState;
        tsKeyExpired = e.tsKeyExpired;
        tsKeyExpiryAt = e.tsKeyExpiryAt;
        tsKeyExpiringSoon = e.tsKeyExpiringSoon;
        powerSaveMode = e.powerSaveMode;
        backgroundDataRestricted = e.backgroundDataRestricted;
        recentBackgroundKillNotice = e.recentBackgroundKillNotice;
        clientCount = e.clientCount;
        clientNames = e.clientNames;
        connectedClients = e.connectedClients;
        pairingLockedUntilElapsed = e.pairingLockedUntilElapsed;
        pairingFailures = e.pairingFailures;
        webhookLast = e.webhookLast;
        webhookLastOk = e.webhookLastOk;
    }

    /** A working copy that an {@link #update} changes before it becomes the next state. */
    static final class Editor {
        boolean funnelReady = false;
        String mcpUrl = "";
        String authUrl = "";
        String lastStatus = "Starting…";
        String setupError = "";
        String funnelHelpUrl = "";
        boolean certProvisioning = false;
        long certProvisioningSince = 0L;
        boolean serviceRunning = false;
        boolean tsOnline = true;
        String tsBackendState = "";
        boolean tsKeyExpired = false;
        long tsKeyExpiryAt = 0L;
        boolean tsKeyExpiringSoon = false;
        boolean powerSaveMode = false;
        boolean backgroundDataRestricted = false;
        String recentBackgroundKillNotice = "";
        int clientCount = -1;
        String clientNames = "";
        List<ConnectedClient> connectedClients = Collections.<ConnectedClient>emptyList();
        long pairingLockedUntilElapsed = 0L;
        int pairingFailures = 0;
        String webhookLast = "";
        boolean webhookLastOk = true;

        private Editor() {
        }

        private Editor(BridgeState s) {
            funnelReady = s.funnelReady;
            mcpUrl = s.mcpUrl;
            authUrl = s.authUrl;
            lastStatus = s.lastStatus;
            setupError = s.setupError;
            funnelHelpUrl = s.funnelHelpUrl;
            certProvisioning = s.certProvisioning;
            certProvisioningSince = s.certProvisioningSince;
            serviceRunning = s.serviceRunning;
            tsOnline = s.tsOnline;
            tsBackendState = s.tsBackendState;
            tsKeyExpired = s.tsKeyExpired;
            tsKeyExpiryAt = s.tsKeyExpiryAt;
            tsKeyExpiringSoon = s.tsKeyExpiringSoon;
            powerSaveMode = s.powerSaveMode;
            backgroundDataRestricted = s.backgroundDataRestricted;
            recentBackgroundKillNotice = s.recentBackgroundKillNotice;
            clientCount = s.clientCount;
            clientNames = s.clientNames;
            connectedClients = s.connectedClients;
            pairingLockedUntilElapsed = s.pairingLockedUntilElapsed;
            pairingFailures = s.pairingFailures;
            webhookLast = s.webhookLast;
            webhookLastOk = s.webhookLastOk;
        }
    }

    /** A change to the state. It runs once, while no other change does. */
    interface Edit {
        void apply(Editor e);
    }

    private static final Object LOCK = new Object();
    private static volatile BridgeState current = new BridgeState(new Editor());

    /** The state as of now. Take it once per use and read every field from that one value. */
    static BridgeState get() {
        return current;
    }

    /**
     * Replaces the state with a copy that edit has changed, and returns it.
     * Keep an edit to assignments: it runs under a lock.
     */
    static BridgeState update(Edit edit) {
        synchronized (LOCK) {
            Editor e = new Editor(current);
            edit.apply(e);
            if (e.connectedClients == null) e.connectedClients = Collections.<ConnectedClient>emptyList();
            BridgeState next = new BridgeState(e);
            current = next;
            return next;
        }
    }
}
