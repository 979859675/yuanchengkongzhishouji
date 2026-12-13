package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Keeps tsfunnel running for as long as the service runs: launches it, reads
 * the events it prints, and tells it when the phone's network changes.
 */
final class TsSupervisor {
    private static final String TAG = "DroidPod";
    private final BridgeService svc;

    TsSupervisor(BridgeService svc) {
        this.svc = svc;
    }

    /** What a line of tsfunnel's output starts with when it is an event and not log text. */
    private static final String EVENT_PREFIX = "@" + LocalLink.eventTag(BridgeService.localSecret) + " ";
    private volatile Process tsProcess;
    private final Object networkPushLock = new Object();
    private ScheduledFuture<?> pendingNetworkPush;
    private String lastPushedNetworkKey = "";
    private ConnectivityManager.NetworkCallback networkCallback;

    void startTsFunnelSupervisor() {
        Thread t = new Thread(() -> {
            while (svc.running) {
                BridgeState.update(bs -> bs.funnelReady = false);
                try {
                    File bin = new File(svc.getApplicationInfo().nativeLibraryDir, "libtsfunnel.so");
                    if (!bin.exists()) {
                        svc.updateStatus(svc.getString(R.string.status_missing_binary, bin.getAbsolutePath()));
                        BridgeService.sleepMs(5000);
                        continue;
                    }
                    File stateDir = new File(svc.getFilesDir(), "tsnet-state");
                    if (!stateDir.exists()) stateDir.mkdirs();

                    SharedPreferences sp = svc.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
                    String hostname = sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME);
                    String authKey = sp.getString(Prefs.KEY_AUTHKEY, "");
                    String mode = Prefs.networkMode(svc);

                    ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Map<String, String> env = pb.environment();
                    env.put("TS_HOSTNAME", hostname);
                    env.put("TS_STATE_DIR", stateDir.getAbsolutePath());
                    env.put("LOCAL_RPC_URL", "http://127.0.0.1:" + BridgeService.LOCAL_RPC_PORT + "/rpc");
                    env.put("LOCAL_SECRET", BridgeService.localSecret);
                    env.put("LOCAL_CONTROL_ADDR", "127.0.0.1:" + BridgeService.LOCAL_CONTROL_PORT);
                    env.put("TS_MODE", mode);
                    // The kill switch has to hold across every restart of the child.
                    if (Prefs.isPaused(svc)) env.put("DROIDPOD_PAUSED", "1");
                    else env.remove("DROIDPOD_PAUSED");
                    env.put("HOME", svc.getFilesDir().getAbsolutePath());
                    env.put("TMPDIR", svc.getCacheDir().getAbsolutePath());
                    NetworkSnapshot netSnap = snapshotActiveNetwork(svc);
                    if (!netSnap.ifaces.isEmpty()) env.put("ANDROID_IFACES", netSnap.ifaces);
                    else env.remove("ANDROID_IFACES");
                    if (!netSnap.defaultIface.isEmpty()) env.put("ANDROID_DEFAULT_IFACE", netSnap.defaultIface);
                    else env.remove("ANDROID_DEFAULT_IFACE");
                    synchronized (networkPushLock) {
                        lastPushedNetworkKey = netSnap.key();
                    }
                    if (authKey != null && !authKey.isEmpty()) {
                        env.put("TS_AUTHKEY", authKey);
                    }

                    BridgeState.update(bs -> {
                        bs.authUrl = "";
                        bs.setupError = "";
                        bs.funnelHelpUrl = "";
                        bs.certProvisioning = false;
                        bs.certProvisioningSince = 0L;
                    });
                    svc.updateStatus(svc.getString(R.string.status_starting_hostname, hostname));
                    Log.i(TAG, "Launching " + bin.getAbsolutePath() + " hostname=" + hostname + " mode=" + mode);
                    Process proc = pb.start();
                    tsProcess = proc;

                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            // The log repeats text that remote callers choose,
                            // so only tagged lines can change any state.
                            if (line.startsWith(EVENT_PREFIX)) {
                                String event = line.substring(EVENT_PREFIX.length());
                                Log.i(TAG, "[tsfunnel] " + event);
                                svc.handleTsEvent(event);
                            } else {
                                Log.i(TAG, "[tsfunnel] " + line);
                            }
                        }
                    }
                    int code = proc.waitFor();
                    BridgeState.update(bs -> {
                        bs.funnelReady = false;
                        bs.certProvisioning = false;
                        bs.certProvisioningSince = 0L;
                    });
                    svc.updateStatus(svc.getString(R.string.status_ts_stopped, code));
                } catch (Exception e) {
                    BridgeState.update(bs -> bs.funnelReady = false);
                    Log.e(TAG, "tsfunnel supervisor error", e);
                    svc.updateStatus(svc.getString(R.string.status_supervisor_error, e.getMessage()));
                }
                BridgeService.sleepMs(3000);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    void restartTsProcess() {
        Process p = tsProcess;
        if (p != null) {
            try {
                p.destroy();
            } catch (Exception ignored) {
            }
        }
    }

    private static final class NetworkSnapshot {
        final String ifaces;
        final String defaultIface;
        final boolean online;

        NetworkSnapshot(String ifaces, String defaultIface, boolean online) {
            this.ifaces = ifaces;
            this.defaultIface = defaultIface;
            this.online = online;
        }

        String key() {
            return online + "|" + defaultIface + "|" + ifaces;
        }
    }

    private static NetworkSnapshot snapshotActiveNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return new NetworkSnapshot("", "", true);
            Network active = cm.getActiveNetwork();
            if (active == null) return new NetworkSnapshot("", "", false);
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            boolean online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            LinkProperties lp = cm.getLinkProperties(active);
            if (lp == null) return new NetworkSnapshot("", "", online);

            String iface = lp.getInterfaceName() == null ? "" : lp.getInterfaceName().trim();
            StringBuilder sb = new StringBuilder();
            if (!iface.isEmpty()) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress addr = la.getAddress();
                    if (addr == null || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (host == null || host.isEmpty()) continue;
                    int scopeIdx = host.indexOf('%');
                    if (scopeIdx > 0) host = host.substring(0, scopeIdx);
                    if (sb.length() > 0) sb.append(';');
                    sb.append(iface).append('=').append(host).append('/').append(la.getPrefixLength());
                }
            }
            return new NetworkSnapshot(sb.toString(), iface, online);
        } catch (Exception e) {
            Log.w(TAG, "snapshotActiveNetwork failed: " + e.getClass().getSimpleName());
            return new NetworkSnapshot("", "", true);
        }
    }

    void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) svc.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleNetworkPush("available", true);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    scheduleNetworkPush("link_changed", false);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    scheduleNetworkPush("capabilities_changed", false);
                }

                @Override
                public void onLost(Network network) {
                    scheduleNetworkPush("lost", true);
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Could not register NetworkCallback: " + e);
            networkCallback = null;
        }
    }

    void unregisterNetworkCallback() {
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) svc.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
            networkCallback = null;
        }
    }

    private void scheduleNetworkPush(String reason, boolean force) {
        if (!svc.running) return;
        synchronized (networkPushLock) {
            if (pendingNetworkPush != null) pendingNetworkPush.cancel(false);
            pendingNetworkPush = svc.monitorScheduler.schedule(
                    () -> pushNetworkSnapshot(reason, force), 500, TimeUnit.MILLISECONDS);
        }
    }

    private void pushNetworkSnapshot(String reason, boolean force) {
        if (!svc.running) return;
        NetworkSnapshot snap = snapshotActiveNetwork(svc);
        String key = snap.key();
        synchronized (networkPushLock) {
            if (!force && key.equals(lastPushedNetworkKey)) return;
            lastPushedNetworkKey = key;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("ifaces", snap.ifaces);
            body.put("default_iface", snap.defaultIface);
            body.put("online", snap.online);
            body.put("reason", reason);
            ControlClient.controlCall("POST", "/control/network", body, 4000);
            Log.i(TAG, "Network update pushed (" + reason + "): online=" + snap.online
                    + " iface=" + snap.defaultIface);
        } catch (Exception e) {
            // tsfunnel may still be starting; clear the cached key so the next
            // callback retries.
            synchronized (networkPushLock) {
                lastPushedNetworkKey = "";
            }
        }
    }
}
