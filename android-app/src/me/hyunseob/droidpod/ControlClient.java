package me.hyunseob.droidpod;

import android.content.Context;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** The app's side of tsfunnel's loopback control API: connected clients, revoke, pause, pairing lock. */
final class ControlClient {
    private static final String LOCAL_CONTROL_BASE = "http://127.0.0.1:" + BridgeService.LOCAL_CONTROL_PORT;

    static final ExecutorService controlPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-control");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean controlSyncQueued = new AtomicBoolean();
    /** Tracks the last delivery already described in BridgeState; reset on locale change. */
    private static volatile long webhookLastAt = -1;

    static void resetWebhookLocaleCache() {
        webhookLastAt = -1;
    }

    /** Refreshes {@link BridgeState#clientCount} in the background; at most one refresh waits at a time. */
    public static void pollControl(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!controlSyncQueued.compareAndSet(false, true)) return;
        controlPool.execute(() -> {
            controlSyncQueued.set(false);
            syncControl(app);
        });
    }

    /** Reads tsfunnel's state and makes its pause flag match the preference. */
    static void syncControl(Context ctx) {
        try {
            JSONObject st = control("GET", "/control/status", null);
            boolean want = Prefs.isPaused(ctx);
            if (st.optBoolean("paused", false) != want) {
                control("POST", "/control/pause", new JSONObject().put("paused", want));
            }
            StringBuilder names = new StringBuilder();
            List<BridgeState.ConnectedClient> list = new ArrayList<>();
            JSONArray clients = st.optJSONArray("clients");
            for (int i = 0; clients != null && i < clients.length(); i++) {
                JSONObject item = clients.getJSONObject(i);
                String id = item.optString("client_id", "").trim();
                String name = item.optString("client_name", "").trim();
                long createdAt = item.optLong("created_at", 0L);
                if (name.isEmpty()) name = id;
                if (!id.isEmpty()) {
                    list.add(new BridgeState.ConnectedClient(id, name, createdAt));
                }
                if (name.isEmpty()) continue;
                if (names.length() > 0) names.append(", ");
                names.append(name);
            }
            JSONObject pairing = st.optJSONObject("pairing");
            long lockedForMs = pairing == null ? 0L : pairing.optLong("locked_for_ms", 0L);
            BridgeState.update(bs -> {
                bs.connectedClients = Collections.unmodifiableList(list);
                bs.clientNames = names.toString();
                bs.clientCount = st.optInt("client_count", list.size());
                bs.pairingFailures = pairing == null ? 0 : pairing.optInt("failures", 0);
                bs.pairingLockedUntilElapsed = lockedForMs > 0 ? SystemClock.elapsedRealtime() + lockedForMs : 0L;
            });
            JSONObject hook = st.optJSONObject("webhook");
            JSONObject last = hook == null ? null : hook.optJSONObject("last");
            // Only notification deliveries are picked up here: a test reports
            // its own result, with more detail, in sendTestWebhook.
            if (last != null && "notification".equals(last.optString("event"))
                    && last.optLong("at") != webhookLastAt) {
                webhookLastAt = last.optLong("at");
                boolean ok = last.optBoolean("ok", false);
                String line = Webhooks.describeDelivery(ctx, "notification", ok, last.optInt("status", 0),
                        last.optString("error", ""), webhookLastAt);
                BridgeState.update(bs -> {
                    bs.webhookLastOk = ok;
                    bs.webhookLast = line;
                });
            }
            JSONObject ts = st.optJSONObject("tailscale");
            if (ts != null) {
                String runtimeAuthUrl = SafeUrls.tailscaleOrEmpty(ts.optString("auth_url", "").trim());
                BridgeState.update(bs -> {
                    bs.tsBackendState = ts.optString("backend_state", "");
                    bs.tsOnline = ts.optBoolean("online", true);
                    bs.tsKeyExpired = ts.optBoolean("key_expired", false);
                    bs.tsKeyExpiryAt = ts.optLong("key_expiry_at", 0L);
                    bs.tsKeyExpiringSoon = ts.optBoolean("key_expiring_soon", false);
                    if (!runtimeAuthUrl.isEmpty()) {
                        bs.authUrl = runtimeAuthUrl;
                        bs.funnelReady = false;
                    } else if (bs.tsOnline && !bs.tsKeyExpired && "Running".equals(bs.tsBackendState)
                            && !bs.mcpUrl.isEmpty()) {
                        bs.authUrl = "";
                    }
                });
            }
        } catch (Exception e) {
            // tsfunnel is starting or restarting; the next poll asks again.
            BridgeState.update(bs -> {
                bs.clientCount = -1;
                bs.clientNames = "";
                bs.connectedClients = Collections.emptyList();
            });
        }
        BridgeService.refreshPowerAndDataState(ctx);
        BridgeService.refreshAlertNotification(ctx);
    }

    /**
     * Revokes one client's registration, tokens, pending approvals and active
     * screen lease in tsfunnel. Blocking; call it off the main thread.
     *
     * @return true if the client was revoked, false if it was already gone
     */
    public static boolean revokeClient(String clientId) throws Exception {
        JSONObject res = controlCall("POST", "/control/revoke", new JSONObject().put("client_id", clientId), 4000);
        int status = res.optInt("http_status", 0);
        if (status == 404) {
            dropCachedClient(clientId);
            return false;
        }
        if (status != 200 || !res.optBoolean("ok", false)) {
            throw new IOException("revoke failed (" + status + "): " + res.optString("error", "unknown"));
        }
        dropCachedClient(clientId);
        PhoneAccessibilityService.hideOverlayNow();
        return true;
    }

    private static void dropCachedClient(String clientId) {
        BridgeState.update(bs -> {
            List<BridgeState.ConnectedClient> next = new ArrayList<>(bs.connectedClients.size());
            StringBuilder names = new StringBuilder();
            for (BridgeState.ConnectedClient c : bs.connectedClients) {
                if (c.clientId.equals(clientId)) continue;
                next.add(c);
                if (!c.clientName.isEmpty()) {
                    if (names.length() > 0) names.append(", ");
                    names.append(c.clientName);
                }
            }
            bs.connectedClients = Collections.unmodifiableList(next);
            bs.clientNames = names.toString();
            bs.clientCount = next.size();
        });
    }

    /** Milliseconds until pairing opens again, or 0 if it is not locked. */
    public static long pairingLockRemainingMs() {
        long until = BridgeState.get().pairingLockedUntilElapsed;
        if (until <= 0L) return 0L;
        return Math.max(0L, until - SystemClock.elapsedRealtime());
    }

    /**
     * Lifts the pairing lockout and clears the wrong-code count in tsfunnel.
     * Blocking; call it off the main thread.
     */
    public static void unlockPairing() throws Exception {
        JSONObject res = control("POST", "/control/pairing_unlock", new JSONObject());
        if (!res.optBoolean("ok", false)) {
            throw new IOException("pairing_unlock failed: " + res.optString("error", "unknown"));
        }
        BridgeState.update(bs -> {
            bs.pairingLockedUntilElapsed = 0L;
            bs.pairingFailures = 0;
        });
    }

    /**
     * Revokes every client, token and pending approval in tsfunnel. Blocking;
     * call it off the main thread.
     *
     * @return how many connected clients lost access
     */
    public static int revokeAll() throws Exception {
        JSONObject res = control("POST", "/control/revoke_all", new JSONObject());
        if (!res.optBoolean("ok", false)) {
            throw new IOException("revoke_all failed: " + res.optString("error", "unknown"));
        }
        BridgeState.update(bs -> {
            bs.clientCount = 0;
            bs.clientNames = "";
            bs.connectedClients = Collections.emptyList();
        });
        PhoneAccessibilityService.hideOverlayNow();
        return res.optInt("revoked_clients", 0);
    }

    /** A control call that must answer 200. */
    private static JSONObject control(String method, String path, JSONObject body) throws Exception {
        JSONObject res = controlCall(method, path, body, 4000);
        int status = res.optInt("http_status", 0);
        if (status != 200) throw new IOException("control " + path + " answered " + status);
        return res;
    }

    /**
     * Calls tsfunnel's control API over the sealed local link and returns its
     * JSON answer, with the status as http_status. Nothing is sent unless the
     * process on the control port proves it holds this launch's secret.
     */
    static JSONObject controlCall(String method, String path, JSONObject body, int readTimeoutMs)
            throws Exception {
        byte[] payload = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        LocalLink.Answer answer = BridgeService.localLink.call(LOCAL_CONTROL_BASE, method, path, payload, 1500, readTimeoutMs);
        String text = new String(answer.body, StandardCharsets.UTF_8);
        JSONObject res = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
        return res.put("http_status", answer.status);
    }

    private ControlClient() {
    }
}
