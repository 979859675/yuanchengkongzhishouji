package me.hyunseob.droidpod;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

public class BridgeService extends Service {
    private static final String TAG = "DroidPod";
    public static final String PREFS = "droidpod_prefs";
    public static final String KEY_HOSTNAME = "ts_hostname";
    public static final String KEY_AUTHKEY = "ts_authkey";
    public static final String KEY_PAIRING_CODE = "pairing_code";
    /** Kill switch: while true, nothing remote reaches the phone. Survives restarts. */
    public static final String KEY_PAUSED = "paused";
    /** Sensitive App Guard, on unless the user turns it off. */
    public static final String KEY_SENSITIVE_GUARD = "sensitive_guard";
    /** On-screen edge glow, status label and agent cursor while an agent controls the phone, on by default. */
    public static final String KEY_SHOW_OVERLAY = "show_overlay";
    /** How the MCP endpoint is served: {@link #MODE_FUNNEL} (default) or {@link #MODE_TAILNET}. */
    public static final String KEY_NETWORK_MODE = "network_mode";
    public static final String MODE_FUNNEL = "funnel";
    public static final String MODE_TAILNET = "tailnet";
    /** Where new notifications are pushed. Empty means the webhook is off. */
    public static final String KEY_WEBHOOK_URL = "webhook_url";
    /** Optional HMAC-SHA256 signing secret for webhook bodies. */
    public static final String KEY_WEBHOOK_SECRET = "webhook_secret";
    /** Optional comma-separated package filter; empty pushes every app the guard allows. */
    public static final String KEY_WEBHOOK_PACKAGES = "webhook_packages";
    public static final String PACKAGE = "me.hyunseob.droidpod";
    public static final String DEFAULT_HOSTNAME = "droidpod";
    /** Restart tsfunnel even when hostname and auth key are unchanged (the UI's explicit restart). */
    public static final String EXTRA_FORCE_RESTART = "force_restart";
    /** Set by MainActivity once the initial 5-step setup has completed at least once. */
    public static final String KEY_SETUP_COMPLETED = "setup_completed_once";
    private static final String KEY_LAST_EXIT_TS = "last_seen_exit_ts";
    public static final String CHANNEL_ID = "droidpod_channel";
    public static final String ALERT_CHANNEL_ID = "droidpod_alerts";
    private static final int ALERT_NOTIFICATION_ID = 2;
    private static final int LOCAL_RPC_PORT = 18787;
    /** tsfunnel's loopback control API (connected clients, revoke, pause). */
    private static final int LOCAL_CONTROL_PORT = 18788;
    private static final String PAUSED_STATUS = "Paused. Remote access is off until you resume.";

    // What the activity and the accessibility service read about this service
    // lives in BridgeState, as one value that is replaced as a whole.

    /** Tracks the last posted alert key so we don't re-buzz the user for the same condition. */
    private static volatile String lastAlertKey = "";
    private static volatile BridgeService instance;
    /**
     * Shared by this process and the tsfunnel child it launches, and new on
     * every app start. It keys both directions of the loopback link and is
     * never sent over it: see {@link LocalLink}.
     */
    private static final String localSecret = randomHex(24);
    private static final LocalLink localLink = new LocalLink(localSecret);
    /** What a line of tsfunnel's output starts with when it is an event and not log text. */
    private static final String EVENT_PREFIX = "@" + LocalLink.eventTag(localSecret) + " ";
    private static final String LOCAL_CONTROL_BASE = "http://127.0.0.1:" + LOCAL_CONTROL_PORT;
    private static final ExecutorService controlPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-control");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean controlSyncQueued = new AtomicBoolean();
    private static volatile Pattern pairingCodePattern;
    /** The saved webhook URL and signing secret, blanked out of DroidPod's own screen like the code. */
    private static volatile String[] webhookRedactions = new String[0];
    /** Which delivery {@link BridgeState#webhookLast} describes, so a poll does not repeat an old one. */
    private static volatile long webhookLastAt = -1;

    private static final int WEBHOOK_MAX_TEXT = 4000;
    private static final int WEBHOOK_MAX_TITLE = 300;
    /**
     * Hands webhook deliveries to tsfunnel one at a time. The queue is short
     * and drops its oldest entry: while tsfunnel is restarting, notifications
     * are not piled up to be sent late.
     */
    private static final ExecutorService webhookPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), r -> {
                Thread t = new Thread(r, "droidpod-webhook");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());

    private volatile boolean running = false;
    private volatile Process tsProcess;
    private volatile ServerSocket rpcServer;
    private final ExecutorService rpcPool = Executors.newCachedThreadPool();
    private final ScheduledExecutorService monitorScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "droidpod-monitor");
        t.setDaemon(true);
        return t;
    });
    private final Object networkPushLock = new Object();
    private ScheduledFuture<?> pendingNetworkPush;
    private String lastPushedNetworkKey = "";
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver powerReceiver;

    /** Longest a single RPC may run. tsfunnel's HTTP timeout is this plus 5 seconds. */
    private static final long MAX_BUDGET_MS = 15000;
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList(
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification"));
    private static final Set<String> OVERLAY_ACTIONS = new HashSet<>(Arrays.asList(
            "get_tree", "screenshot", "wait", "click", "type", "scroll", "global_action", "open_app", "open_url"));
    private static final int JOURNAL_SIZE = 5;

    /**
     * One input at a time. A second caller is turned away at once instead of
     * queueing, because two agents driving the same screen would each act on a
     * tree the other has already changed.
     */
    private static final ReentrantLock inputLock = new ReentrantLock();
    private static volatile String busyWith = "";

    private static final class JournalEntry {
        String tool;
        long ts;
        String outcome = "in_flight";
        String summary;
        String errorCode;
        long tookMs = -1;
    }

    /** The last few inputs, so a client that got "unknown" can see what really happened. */
    private static final ArrayDeque<JournalEntry> journal = new ArrayDeque<>();


    /** Starts the service if needed. Safe to call repeatedly; a running bridge is left untouched. */
    public static void ensureStarted(Context ctx) {
        start(ctx, null, null);
    }

    public static void start(Context ctx, String hostname, String authKey) {
        Intent svc = new Intent(ctx, BridgeService.class);
        if (hostname != null && !hostname.isEmpty()) svc.putExtra(KEY_HOSTNAME, hostname);
        if (authKey != null && !authKey.isEmpty()) svc.putExtra(KEY_AUTHKEY, authKey);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (RuntimeException e) {
            // Background-start restrictions; the next foreground entry point retries.
            Log.w(TAG, "Could not start BridgeService: " + e);
        }
    }

    /** The 6-digit code a client must enter on the OAuth consent page. Created on first use. */
    public static String getPairingCode(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        synchronized (BridgeService.class) {
            String code = sp.getString(KEY_PAIRING_CODE, "");
            if (code.length() != 6) {
                code = newPairingCode();
                sp.edit().putString(KEY_PAIRING_CODE, code).apply();
            }
            rememberForRedaction(code);
            return code;
        }
    }

    /** Replaces the pairing code. tsfunnel reads it per approval, so this needs no restart. */
    public static String rotatePairingCode(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        synchronized (BridgeService.class) {
            String code = newPairingCode();
            sp.edit().putString(KEY_PAIRING_CODE, code).apply();
            rememberForRedaction(code);
            return code;
        }
    }

    /**
     * Every caller that can put the code on screen gets it from the two
     * methods above, so the pattern is always in place before the code is.
     */
    private static void rememberForRedaction(String code) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < code.length(); i++) {
            // Digits may be grouped or spaced out on screen ("123 456").
            if (i > 0) re.append("[\\s\\p{Z}\\p{Pd}._]*");
            re.append(code.charAt(i));
        }
        pairingCodePattern = Pattern.compile(re.toString());
    }

    /**
     * Blanks the pairing code out of text read from DroidPod's own screen. A
     * remote client that could read the code could pass it on and let someone
     * else pair, so no tool result may ever contain it.
     */
    public static String redactPairingCode(String s) {
        Pattern p = pairingCodePattern;
        if (p == null || s == null || s.isEmpty()) return s;
        return p.matcher(s).replaceAll("[hidden]");
    }

    /**
     * Everything that must not be read off DroidPod's own screen: the pairing
     * code, and the webhook URL and signing secret. A webhook URL often carries
     * a token of its own, and the secret lets its holder forge deliveries.
     */
    public static String redactOwnSecrets(String s) {
        if (s == null || s.isEmpty()) return s;
        for (String secret : webhookRedactions) {
            if (s.contains(secret)) s = s.replace(secret, "[hidden]");
        }
        return redactPairingCode(s);
    }

    public static String networkMode(Context ctx) {
        String mode = ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_NETWORK_MODE, MODE_FUNNEL);
        return MODE_TAILNET.equals(mode) ? MODE_TAILNET : MODE_FUNNEL;
    }

    /**
     * Switches between Public Funnel and Tailnet Only. The preference is read
     * on every launch of tsfunnel, so the restart is what applies it.
     */
    public static void setNetworkMode(Context ctx, String mode) {
        Context app = ctx.getApplicationContext();
        String want = MODE_TAILNET.equals(mode) ? MODE_TAILNET : MODE_FUNNEL;
        if (want.equals(networkMode(app))) return;
        app.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_NETWORK_MODE, want).commit();
        Log.i(TAG, "network_mode=" + want);
        BridgeService svc = instance;
        if (svc != null) {
            BridgeState.update(bs -> bs.funnelReady = false);
            svc.updateStatus(MODE_TAILNET.equals(want) ? "Switching to Tailnet Only…" : "Switching to Public Funnel…");
            svc.restartTsProcess();
        } else {
            ensureStarted(app);
        }
    }

    // ---- Notification webhook ----------------------------------------------

    public static String webhookUrl(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_URL);
    }

    public static String webhookSecret(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_SECRET);
    }

    public static String webhookPackages(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_PACKAGES);
    }

    /** Every read refreshes the redaction list, so it is in place before a value can reach the screen. */
    private static String webhookPref(Context ctx, String key) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        rememberWebhookForRedaction(sp.getString(KEY_WEBHOOK_URL, ""), sp.getString(KEY_WEBHOOK_SECRET, ""));
        return sp.getString(key, "");
    }

    private static void rememberWebhookForRedaction(String url, String secret) {
        List<String> out = new ArrayList<>();
        // Anything shorter would blank ordinary words out of the tree.
        if (url.length() >= 4) out.add(url);
        if (secret.length() >= 4) out.add(secret);
        webhookRedactions = out.toArray(new String[0]);
    }

    /** Whether url is something the webhook can be pointed at. The real checks run in tsfunnel. */
    public static boolean looksLikeWebhookUrl(String url) {
        Uri u = Uri.parse(url);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
        return ("http".equals(scheme) || "https".equals(scheme)) && u.getHost() != null && !u.getHost().isEmpty();
    }

    public static void saveWebhook(Context ctx, String url, String secret, String packages) {
        StringBuilder filter = new StringBuilder();
        for (String pkg : packages.split("[,\\s]+")) {
            if (pkg.isEmpty()) continue;
            if (filter.length() > 0) filter.append(", ");
            filter.append(pkg);
        }
        rememberWebhookForRedaction(url, secret);
        ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_WEBHOOK_URL, url)
                .putString(KEY_WEBHOOK_SECRET, secret)
                .putString(KEY_WEBHOOK_PACKAGES, filter.toString())
                .commit();
        BridgeState.update(bs -> {
            bs.webhookLast = "";
            bs.webhookLastOk = true;
        });
        // Never the URL or the secret: logcat is readable over adb.
        Log.i(TAG, "webhook " + (url.isEmpty() ? "off" : "saved") + " signed=" + !secret.isEmpty()
                + " filtered=" + (filter.length() > 0));
    }

    /** An entry is a package name, or a prefix ending in ".*", as in {@link SensitiveApps}. */
    static boolean matchesPackageFilter(String filter, String pkg) {
        if (filter == null || filter.trim().isEmpty()) return true;
        for (String entry : filter.split("[,\\s]+")) {
            if (entry.isEmpty()) continue;
            if (entry.endsWith(".*")) {
                String stem = entry.substring(0, entry.length() - 2);
                if (pkg.equals(stem) || pkg.startsWith(stem + ".")) return true;
            } else if (entry.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pushes one notification to the configured webhook, unless something
     * says it must stay on the phone. All of the rules are here, in front of
     * the only code that hands a notification to tsfunnel: no webhook while
     * paused, none for an app behind Sensitive App Guard, none for DroidPod
     * itself, and none for an app outside the user's package filter.
     *
     * @param notification id, package, title, text, timestamp, replyable and
     *     optionally room and reply_key
     * @return whether the notification was accepted for delivery
     */
    public static boolean dispatchNotificationWebhook(Context ctx, JSONObject notification) {
        Context app = ctx.getApplicationContext();
        String url = webhookUrl(app);
        if (url.isEmpty()) return false;
        String pkg = notification.optString("package", "");
        if (pkg.isEmpty() || PACKAGE.equals(pkg)) return false;
        if (isPaused(app)) return false;
        if (sensitiveGuardEnabled(app) && SensitiveApps.isSensitive(pkg)) return false;
        if (!matchesPackageFilter(webhookPackages(app), pkg)) return false;
        String secret = webhookSecret(app);

        webhookPool.execute(() -> {
            try {
                // Both switches may have been flipped while this waited its turn.
                if (isPaused(app)) return;
                if (sensitiveGuardEnabled(app) && SensitiveApps.isSensitive(pkg)) return;
                notification.put("app", appLabel(app, pkg));
                notification.put("title", clip(notification.optString("title", ""), WEBHOOK_MAX_TITLE));
                notification.put("text", clip(notification.optString("text", ""), WEBHOOK_MAX_TEXT));
                JSONObject req = new JSONObject();
                req.put("url", url);
                req.put("secret", secret);
                req.put("event", "notification");
                req.put("notification", notification);
                controlCall("POST", "/control/webhook", req, 4000);
            } catch (Exception e) {
                // tsfunnel is starting or restarting. The class name only: the
                // message could quote the request.
                Log.w(TAG, "webhook handoff failed: " + e.getClass().getSimpleName());
            }
        });
        return true;
    }

    /**
     * Sends a test event to the saved webhook and waits for the receiver's
     * answer. Blocking; call it off the main thread.
     *
     * @return whether the receiver accepted it; {@link BridgeState#webhookLast} says what happened
     */
    public static boolean sendTestWebhook(Context ctx) {
        Context app = ctx.getApplicationContext();
        boolean ok = false;
        String line;
        try {
            JSONObject req = new JSONObject();
            req.put("url", webhookUrl(app));
            req.put("secret", webhookSecret(app));
            req.put("event", "test");
            req.put("wait", true);
            // tsfunnel gives the receiver 8 seconds.
            JSONObject res = controlCall("POST", "/control/webhook", req, 12000);
            ok = res.optBoolean("ok", false);
            line = describeDelivery("test", ok, res.optInt("status", 0), res.optString("error", ""), 0);
        } catch (Exception e) {
            line = "Last test failed: the server is starting. Try again in a moment.";
        }
        boolean accepted = ok;
        String result = line;
        BridgeState.update(bs -> {
            bs.webhookLastOk = accepted;
            bs.webhookLast = result;
        });
        return ok;
    }

    private static String describeDelivery(String event, boolean ok, int status, String error, long atSeconds) {
        String what = "test".equals(event) ? "test" : "notification";
        String line = ok ? "Last " + what + ": " + status + " OK"
                : "Last " + what + " failed: " + (error.isEmpty() ? "no answer" : error);
        if (atSeconds > 0) {
            line += " · " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(atSeconds * 1000));
        }
        return line;
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String appLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    public static boolean isPaused(Context ctx) {
        return ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_PAUSED, false);
    }

    /**
     * Flips the kill switch. The preference is the source of truth: it gates
     * the local RPC at once, is pushed to the running tsfunnel, and is handed
     * to every tsfunnel started later.
     */
    public static void setPaused(Context ctx, boolean paused) {
        Context app = ctx.getApplicationContext();
        app.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_PAUSED, paused).commit();
        Log.i(TAG, "paused=" + paused);
        if (paused) PhoneAccessibilityService.hideOverlayNow();
        BridgeService svc = instance;
        if (svc != null) svc.postStatus();
        controlPool.execute(() -> syncControl(app));
    }

    public static boolean sensitiveGuardEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_SENSITIVE_GUARD, true);
    }

    public static void setSensitiveGuard(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_SENSITIVE_GUARD, enabled).apply();
        Log.i(TAG, "sensitive_guard=" + enabled);
    }

    public static boolean showOverlayEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_SHOW_OVERLAY, true);
    }

    public static void setShowOverlay(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_SHOW_OVERLAY, enabled).apply();
        Log.i(TAG, "show_overlay=" + enabled);
        if (!enabled) PhoneAccessibilityService.hideOverlayNow();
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
    private static void syncControl(Context ctx) {
        try {
            JSONObject st = control("GET", "/control/status", null);
            boolean want = isPaused(ctx);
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
                String line = describeDelivery("notification", ok, last.optInt("status", 0),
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
        refreshPowerAndDataState(ctx);
        refreshAlertNotification(ctx);
    }

    /** Whole days remaining before the Tailscale node key expires, or -1 if expiry is disabled. */
    public static int daysUntilKeyExpiry() {
        long exp = BridgeState.get().tsKeyExpiryAt;
        if (exp <= 0L) return -1;
        long remainSec = exp - (System.currentTimeMillis() / 1000L);
        if (remainSec <= 0L) return 0;
        return (int) Math.max(1L, (remainSec + 86399L) / 86400L);
    }

    /** Clears the background-kill notice after the user acknowledges it in the UI. */
    public static void dismissBackgroundKillNotice(Context ctx) {
        BridgeState.update(bs -> bs.recentBackgroundKillNotice = "");
        refreshAlertNotification(ctx);
    }

    /**
     * Reads Android's current Battery Saver and Data Saver flags. They are
     * reported in phone_status for reference only: a foreground service is
     * exempt from Data Saver, and the battery optimization exemption also keeps
     * Battery Saver's network restriction off DroidPod (verified on device), so
     * neither one raises an alert. A missing battery exemption has its own.
     */
    public static void refreshPowerAndDataState(Context ctx) {
        if (ctx == null) return;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean saving = pm != null && pm.isPowerSaveMode();
            BridgeState.update(bs -> bs.powerSaveMode = saving);
        } catch (Exception ignored) {
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            boolean restricted = cm != null
                    && cm.getRestrictBackgroundStatus() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED;
            BridgeState.update(bs -> bs.backgroundDataRestricted = restricted);
        } catch (Exception ignored) {
        }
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
    private static JSONObject controlCall(String method, String path, JSONObject body, int readTimeoutMs)
            throws Exception {
        byte[] payload = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        LocalLink.Answer answer = localLink.call(LOCAL_CONTROL_BASE, method, path, payload, 1500, readTimeoutMs);
        String text = new String(answer.body, StandardCharsets.UTF_8);
        JSONObject res = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
        return res.put("http_status", answer.status);
    }

    private static String newPairingCode() {
        return String.format(Locale.US, "%06d", new SecureRandom().nextInt(1_000_000));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Notification notif = buildNotification("DroidPod standalone starting...");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, notif);
        }
        running = true;
        BridgeState.update(bs -> bs.serviceRunning = true);
        instance = this;
        getPairingCode(this);
        webhookUrl(this);
        refreshPowerAndDataState(this);
        checkRecentBackgroundKill();
        if (isPaused(this)) postStatus();
        registerNetworkCallback();
        registerPowerReceivers();
        startLocalRpcServer();
        startTsFunnelSupervisor();
        // Periodically sync Tailscale health & battery/data restrictions in the
        // background so alerts surface even when the user hasn't opened the app.
        monitorScheduler.scheduleWithFixedDelay(() -> {
            if (!running) return;
            syncControl(getApplicationContext());
        }, 1, 5, TimeUnit.MINUTES);
        refreshAlertNotification(this);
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

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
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

    private void scheduleNetworkPush(String reason, boolean force) {
        if (!running) return;
        synchronized (networkPushLock) {
            if (pendingNetworkPush != null) pendingNetworkPush.cancel(false);
            pendingNetworkPush = monitorScheduler.schedule(
                    () -> pushNetworkSnapshot(reason, force), 500, TimeUnit.MILLISECONDS);
        }
    }

    private void pushNetworkSnapshot(String reason, boolean force) {
        if (!running) return;
        NetworkSnapshot snap = snapshotActiveNetwork(this);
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
            controlCall("POST", "/control/network", body, 4000);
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

    private void registerPowerReceivers() {
        try {
            powerReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    refreshPowerAndDataState(context);
                    refreshAlertNotification(context);
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
            filter.addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(powerReceiver, filter);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not register power receiver: " + e);
            powerReceiver = null;
        }
    }

    /**
     * Checks Android's process exit history (API 30+) to detect when the OS or
     * OEM battery manager killed DroidPod in the background.
     */
    private void checkRecentBackgroundKill() {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
            if (exits == null || exits.isEmpty()) return;
            ApplicationExitInfo latest = exits.get(0);
            long ts = latest.getTimestamp();
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            long seen = sp.getLong(KEY_LAST_EXIT_TS, 0L);
            if (ts <= seen) return;
            sp.edit().putLong(KEY_LAST_EXIT_TS, ts).apply();
            // Do not warn before the user has finished initial setup once.
            if (!sp.getBoolean(KEY_SETUP_COMPLETED, false)) return;

            int reason = latest.getReason();
            if (reason == ApplicationExitInfo.REASON_LOW_MEMORY) {
                BridgeState.update(bs -> bs.recentBackgroundKillNotice = "Android stopped DroidPod due to low memory. Keep battery usage Unrestricted.");
            } else if (reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE
                    || reason == ApplicationExitInfo.REASON_FREEZER
                    || reason == ApplicationExitInfo.REASON_OTHER) {
                BridgeState.update(bs -> bs.recentBackgroundKillNotice = "Android stopped DroidPod in the background earlier. Check battery and autostart settings.");
            }
        } catch (Exception e) {
            Log.w(TAG, "checkRecentBackgroundKill failed: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean changed = intent.getBooleanExtra(EXTRA_FORCE_RESTART, false);
            if (intent.hasExtra(KEY_HOSTNAME)) {
                String h = intent.getStringExtra(KEY_HOSTNAME);
                if (h != null && !h.trim().isEmpty() && !h.trim().equals(sp.getString(KEY_HOSTNAME, DEFAULT_HOSTNAME))) {
                    sp.edit().putString(KEY_HOSTNAME, h.trim()).apply();
                    changed = true;
                }
            }
            if (intent.hasExtra(KEY_AUTHKEY)) {
                String k = intent.getStringExtra(KEY_AUTHKEY);
                if (k != null && !k.trim().isEmpty() && !k.trim().equals(sp.getString(KEY_AUTHKEY, ""))) {
                    sp.edit().putString(KEY_AUTHKEY, k.trim()).apply();
                    changed = true;
                }
            }
            if (changed) {
                BridgeState.update(bs -> bs.mcpUrl = "");
                restartTsProcess();
            }
        }
        return START_STICKY;
    }

    public void restartTsProcess() {
        Process p = tsProcess;
        if (p != null) {
            try {
                p.destroy();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Keeps the RPC server up for the life of the service. Another app can
     * hold the port, by accident or to pose as this server, so a failed bind
     * is retried until the port is free again; tsfunnel sends nothing to a
     * listener that cannot prove it holds this launch's secret.
     */
    private void startLocalRpcServer() {
        Thread t = new Thread(() -> {
            boolean reported = false;
            while (running) {
                try (ServerSocket server = new ServerSocket(LOCAL_RPC_PORT, 16, InetAddress.getByName("127.0.0.1"))) {
                    rpcServer = server;
                    reported = false;
                    Log.i(TAG, "Local RPC server listening on 127.0.0.1:" + LOCAL_RPC_PORT);
                    while (running) {
                        Socket sock = server.accept();
                        try {
                            rpcPool.execute(() -> handleLocalHttp(sock));
                        } catch (RuntimeException e) {
                            try {
                                sock.close();
                            } catch (IOException ignored) {
                            }
                        }
                    }
                } catch (Exception e) {
                    if (!running) break;
                    if (!reported) {
                        reported = true;
                        Log.e(TAG, "Local RPC server cannot listen on 127.0.0.1:" + LOCAL_RPC_PORT
                                + " (is another app using the port?); retrying", e);
                    }
                    sleepMs(2000);
                }
            }
        }, "droidpod-rpc");
        t.setDaemon(true);
        t.start();
    }

    private void handleLocalHttp(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            localLink.serve(sock, (method, path, body) -> {
                if (!"POST".equals(method) || !"/rpc".equals(path)) {
                    return new LocalLink.Answer(404, "{\"ok\":false,\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
                }
                JSONObject resp = new JSONObject();
                try {
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    String action = req.optString("action", "");
                    JSONObject params = req.optJSONObject("params");
                    if (params == null) params = new JSONObject();
                    long budget = Math.max(1000, Math.min(req.optLong("deadline_ms", MAX_BUDGET_MS), MAX_BUDGET_MS));
                    String callerName = req.optString("caller_name", "");
                    // Set here on every request, so a client cannot name another one in its arguments.
                    params.put(PARAM_CALLER_ID, req.optString("caller_id", ""));
                    long leaseTtlMs = Math.max(0L, req.optLong("lease_ttl_ms", 0L));
                    JSONObject result = dispatch(action, params, SystemClock.uptimeMillis() + budget, callerName, leaseTtlMs);
                    resp.put("ok", true);
                    resp.put("result", result);
                } catch (Exception e) {
                    resp.put("ok", false);
                    resp.put("error_code", "bad_request");
                    resp.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
                }
                return new LocalLink.Answer(200, resp.toString().getBytes(StandardCharsets.UTF_8));
            });
        } catch (Exception e) {
            // The class name only: the message could quote the request.
            Log.e(TAG, "handleLocalHttp error: " + e.getClass().getSimpleName());
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void startTsFunnelSupervisor() {
        Thread t = new Thread(() -> {
            while (running) {
                BridgeState.update(bs -> bs.funnelReady = false);
                try {
                    File bin = new File(getApplicationInfo().nativeLibraryDir, "libtsfunnel.so");
                    if (!bin.exists()) {
                        updateStatus("Missing libtsfunnel.so at " + bin.getAbsolutePath());
                        sleepMs(5000);
                        continue;
                    }
                    File stateDir = new File(getFilesDir(), "tsnet-state");
                    if (!stateDir.exists()) stateDir.mkdirs();

                    SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
                    String hostname = sp.getString(KEY_HOSTNAME, DEFAULT_HOSTNAME);
                    String authKey = sp.getString(KEY_AUTHKEY, "");
                    String mode = networkMode(this);

                    ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Map<String, String> env = pb.environment();
                    env.put("TS_HOSTNAME", hostname);
                    env.put("TS_STATE_DIR", stateDir.getAbsolutePath());
                    env.put("LOCAL_RPC_URL", "http://127.0.0.1:" + LOCAL_RPC_PORT + "/rpc");
                    env.put("LOCAL_SECRET", localSecret);
                    env.put("LOCAL_CONTROL_ADDR", "127.0.0.1:" + LOCAL_CONTROL_PORT);
                    env.put("TS_MODE", mode);
                    // The kill switch has to hold across every restart of the child.
                    if (isPaused(this)) env.put("DROIDPOD_PAUSED", "1");
                    else env.remove("DROIDPOD_PAUSED");
                    env.put("HOME", getFilesDir().getAbsolutePath());
                    env.put("TMPDIR", getCacheDir().getAbsolutePath());
                    NetworkSnapshot netSnap = snapshotActiveNetwork(this);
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
                    updateStatus("Starting Tailscale as \"" + hostname + "\"…");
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
                                handleTsEvent(event);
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
                    updateStatus("Tailscale process stopped (" + code + "). Restarting…");
                } catch (Exception e) {
                    BridgeState.update(bs -> bs.funnelReady = false);
                    Log.e(TAG, "tsfunnel supervisor error", e);
                    updateStatus("Error: " + e.getMessage());
                }
                sleepMs(3000);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /**
     * Turns one of tsfunnel's events into the state the UI shows. An event is
     * a line tsfunnel marked with this launch's event tag (events.go); the
     * marker has to open the line.
     */
    private void handleTsEvent(String event) {
        String v;
        if ((v = marker(event, "FUNNEL_HELP_URL=")) != null) {
            String link = SafeUrls.tailscaleOrEmpty(v);
            BridgeState.update(bs -> bs.funnelHelpUrl = link);
        } else if ((v = marker(event, "FUNNEL_ERROR=")) != null) {
            String error = v;
            BridgeState.update(bs -> bs.setupError = error);
            updateStatus("Funnel is not enabled for this tailnet yet.");
        } else if ((v = marker(event, "TAILNET_ERROR=")) != null) {
            String error = v;
            BridgeState.update(bs -> bs.setupError = error);
            updateStatus("MagicDNS and HTTPS certificates are not enabled for this tailnet yet.");
        } else if (event.equals("FUNNEL_LISTENING") || event.equals("TAILNET_LISTENING")) {
            BridgeState.update(bs -> {
                bs.setupError = "";
                bs.funnelHelpUrl = "";
            });
        } else if ((v = marker(event, "MCP_URL=")) != null) {
            String url = v;
            BridgeState.update(bs -> {
                bs.mcpUrl = url;
                bs.authUrl = "";
            });
            updateStatus(MODE_TAILNET.equals(networkMode(this))
                    ? "Joined the tailnet. Starting the Tailnet-only listener…"
                    : "Joined the tailnet. Opening Funnel…");
        } else if (marker(event, "CERT_PROVISIONING=") != null) {
            BridgeState.update(bs -> {
                bs.certProvisioning = true;
                if (bs.certProvisioningSince == 0L) bs.certProvisioningSince = SystemClock.elapsedRealtime();
            });
            updateStatus("Getting a Let's Encrypt certificate… The first time can take a minute.");
        } else if ((v = marker(event, "CERT_ERROR=")) != null) {
            updateStatus("Certificate request failed, retrying: " + v);
        } else if (marker(event, "CERT_READY=") != null) {
            BridgeState.update(bs -> {
                bs.certProvisioning = false;
                bs.certProvisioningSince = 0L;
            });
        } else if (event.startsWith("READY Funnel listening")) {
            BridgeState.update(bs -> {
                bs.funnelReady = true;
                bs.tsOnline = true;
                bs.tsKeyExpired = false;
                bs.authUrl = "";
            });
            updateStatus("Serving MCP over Tailscale Funnel.");
            refreshAlertNotification(this);
        } else if (event.startsWith("READY Tailnet-only listening")) {
            BridgeState.update(bs -> {
                bs.funnelReady = true;
                bs.tsOnline = true;
                bs.tsKeyExpired = false;
                bs.authUrl = "";
            });
            updateStatus("Serving MCP on your Tailnet only.");
            refreshAlertNotification(this);
        } else if ((v = marker(event, "TS_NEEDS_LOGIN=")) != null) {
            String link = SafeUrls.tailscaleOrEmpty(v);
            BridgeState.update(bs -> {
                bs.funnelReady = false;
                bs.tsOnline = false;
                bs.authUrl = link;
            });
            updateStatus("Tailscale sign-in required. Open DroidPod to reconnect.");
            refreshAlertNotification(this);
        } else if ((v = marker(event, "TS_OFFLINE=")) != null) {
            boolean keyExpired = "key_expired".equals(v);
            boolean needsLogin = "needs_login".equals(v);
            BridgeState now = BridgeState.update(bs -> {
                bs.tsOnline = false;
                if (keyExpired) bs.tsKeyExpired = true;
                if (keyExpired || needsLogin) bs.funnelReady = false;
            });
            if (keyExpired) {
                updateStatus("Tailscale key expired. Sign in again to reconnect.");
            } else if (needsLogin) {
                updateStatus("Tailscale sign-in required.");
            } else if (now.funnelReady) {
                updateStatus("Tailscale connection interrupted. Reconnecting…");
            }
            refreshAlertNotification(this);
        } else if (event.equals("TS_ONLINE")) {
            BridgeState now = BridgeState.update(bs -> {
                bs.tsOnline = true;
                bs.tsKeyExpired = false;
                bs.authUrl = "";
                if (!bs.mcpUrl.isEmpty()) bs.funnelReady = true;
            });
            if (!now.mcpUrl.isEmpty()) {
                updateStatus(MODE_TAILNET.equals(networkMode(this))
                        ? "Serving MCP on your Tailnet only."
                        : "Serving MCP over Tailscale Funnel.");
            }
            refreshAlertNotification(this);
        } else if ((v = marker(event, "TS_LOGIN_URL=")) != null) {
            // The sign-in link tsnet prints while the node is logged out.
            String link = SafeUrls.tailscaleOrEmpty(v);
            if (!link.isEmpty() && !BridgeState.get().funnelReady) {
                BridgeState.update(bs -> bs.authUrl = link);
                updateStatus("Sign in to Tailscale to bring this phone online.");
                refreshAlertNotification(this);
            }
        }
    }

    /** The value of an event that opens with key, or null for any other event. */
    private static String marker(String event, String key) {
        return event.startsWith(key) ? event.substring(key.length()).trim() : null;
    }

    /**
     * Runs one RPC and always answers with a result object: failures are
     * structured (outcome / error_code) rather than thrown, so the MCP client
     * can tell "nothing happened" from "something may have happened".
     */
    /** Where the RPC handler puts the calling client's id among an action's parameters. */
    private static final String PARAM_CALLER_ID = "_caller_id";

    private JSONObject dispatch(String action, JSONObject p, long deadline, String callerName, long leaseTtlMs) {
        // tsfunnel already refuses everything while paused; this holds even if
        // the two ever disagree. Only the consent page's code lookup passes,
        // and tsfunnel does not approve anything while paused either.
        if (isPaused(this) && !"pairing_code".equals(action)) {
            return BridgeException.guarded("paused", "DroidPod is paused on the phone.").toJson(true);
        }
        boolean showOverlay = OVERLAY_ACTIONS.contains(action);
        PhoneAccessibilityService ax = showOverlay ? PhoneAccessibilityService.instance : null;
        if (!MUTATING.contains(action)) {
            boolean overlayStarted = startOverlay(ax, callerName, action);
            JSONObject result;
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, false);
            } catch (Throwable t) {
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            }
            if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
            return result;
        }

        if (!inputLock.tryLock()) {
            return BridgeException.notSent("busy",
                    "Another input (phone_" + busyWith + ") is still running on the phone.").toJson(true);
        }
        JournalEntry entry = journalBegin(action, p);
        JSONObject result;
        boolean overlayStarted = false;
        try {
            busyWith = action;
            overlayStarted = startOverlay(ax, callerName, action);
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, true);
            } catch (Throwable t) {
                // An unexpected failure mid-action says nothing about delivery.
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.unknown("internal_error", String.valueOf(t)).toJson(true);
            }
        } finally {
            busyWith = "";
            inputLock.unlock();
        }
        if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
        journalEnd(entry, result);
        return result;
    }

    /**
     * Shows the control indicator for an action, unless a protected app is on
     * screen. In that case an indicator still up from an earlier action comes
     * down at once rather than lingering over the protected app until its
     * lease runs out.
     */
    private static boolean startOverlay(PhoneAccessibilityService ax, String callerName, String action) {
        if (ax == null) return false;
        if (ax.sensitiveOnScreen() != null) {
            ax.hideOverlay();
            return false;
        }
        ax.overlayActionStart(callerName, action);
        return true;
    }

    private void finishOverlay(PhoneAccessibilityService ax, JSONObject result, long leaseTtlMs) {
        String code = result != null ? result.optString("error_code", "") : "";
        if ("blocked_app".equals(code) || "paused".equals(code) || ax.sensitiveOnScreen() != null) {
            ax.hideOverlay();
            return;
        }
        ax.overlayActionEnd(leaseTtlMs);
    }

    private JSONObject failure(BridgeException e, JSONObject p, boolean mutating) {
        JSONObject out = e.toJson(mutating);
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (!p.optBoolean("return_tree", true)) {
            out.remove("screen");
        } else if (e.attachScreen && ax != null && !out.has("screen")) {
            try {
                out.put("screen", ax.captureAfterFailure(p));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static JournalEntry journalBegin(String action, JSONObject p) {
        JournalEntry e = new JournalEntry();
        e.tool = "phone_" + action;
        e.ts = System.currentTimeMillis();
        e.summary = summarize(action, p);
        synchronized (journal) {
            journal.addLast(e);
            while (journal.size() > JOURNAL_SIZE) journal.removeFirst();
        }
        return e;
    }

    private static void journalEnd(JournalEntry e, JSONObject result) {
        synchronized (journal) {
            e.outcome = result.optString("outcome", BridgeException.UNKNOWN);
            e.errorCode = result.has("error_code") ? result.optString("error_code") : null;
            e.tookMs = System.currentTimeMillis() - e.ts;
            String pkg = result.optString("package", "");
            if (!pkg.isEmpty() && !e.summary.contains(pkg)) e.summary += " -> " + pkg;
        }
    }

    private static JSONArray journalJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (journal) {
            for (JournalEntry e : journal) {
                JSONObject o = new JSONObject();
                o.put("tool", e.tool);
                o.put("ts", e.ts);
                o.put("outcome", e.outcome);
                o.put("summary", e.summary);
                if (e.errorCode != null) o.put("error_code", e.errorCode);
                if (e.tookMs >= 0) o.put("took_ms", e.tookMs);
                arr.put(o);
            }
        }
        return arr;
    }

    private static String shorten(String s) {
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** What the input was, without its payload: typed text and reply bodies stay out of the journal. */
    private static String summarize(String action, JSONObject p) {
        switch (action) {
            case "click": {
                String how;
                if (p.has("node_id")) how = "node_id=" + p.optInt("node_id");
                else if (p.has("text")) how = "text=\"" + shorten(p.optString("text")) + "\"";
                else if (p.has("res_id")) how = "res_id=" + p.optString("res_id");
                else how = "(" + p.optInt("x") + "," + p.optInt("y") + ")";
                if (p.has("text") && p.has("res_id")) how += " res_id=" + p.optString("res_id");
                return (p.optBoolean("long_click") ? "long-click " : "click ") + how;
            }
            case "type": {
                String s = p.has("text") && !p.isNull("text")
                        ? (p.optBoolean("append") ? "append " : "set ") + p.optString("text").length() + " chars"
                        : "no text";
                if (p.has("node_id")) s += " node_id=" + p.optInt("node_id");
                if (p.optBoolean("submit")) s += " +submit";
                return s;
            }
            case "scroll":
                if (p.has("x1")) {
                    return "swipe (" + p.optInt("x1") + "," + p.optInt("y1") + ")->("
                            + p.optInt("x2") + "," + p.optInt("y2") + ")";
                }
                return p.optString("direction", "down")
                        + (p.has("until_text") ? " until \"" + shorten(p.optString("until_text")) + "\"" : "");
            case "global_action":
                return p.optString("action");
            case "open_app":
                return p.optString("app");
            case "open_url": {
                Uri u = Uri.parse(p.optString("url"));
                return String.valueOf(u.getScheme()) + "://" + (u.getHost() == null ? "" : u.getHost());
            }
            case "reply_notification":
                return p.optString("message").length() + " chars"
                        + (p.has("operation_id") ? " op=" + shorten(p.optString("operation_id")) : "");
            default:
                return action;
        }
    }

    private JSONObject dispatchInner(String action, JSONObject p, long deadline) throws Exception {
        // Only tsfunnel's consent handler asks for this; it is not an MCP tool.
        if ("pairing_code".equals(action)) {
            return new JSONObject().put("code", getPairingCode(this));
        }

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;

        if ("status".equals(action)) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            refreshPowerAndDataState(this);
            boolean accessibilityEnabled = ax != null;
            boolean notifListenerEnabled = NotificationBridgeService.instance != null;
            boolean batteryOptIgnored = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            boolean postNotifsGranted = postNotificationsGranted();

            BridgeState st = BridgeState.get();
            JSONObject out = new JSONObject();
            out.put("standalone_on_phone", true);
            out.put("funnel_ready", st.funnelReady);
            out.put("tailscale_online", st.tsOnline);
            out.put("tailscale_key_expired", st.tsKeyExpired);
            if (st.tsKeyExpiryAt > 0L) out.put("tailscale_key_expiry_at", st.tsKeyExpiryAt);
            if (st.tsKeyExpiringSoon) out.put("tailscale_key_expiring_soon", true);
            out.put("network_mode", networkMode(this));
            out.put("mcp_url", st.mcpUrl);
            out.put("accessibility_enabled", accessibilityEnabled);
            out.put("notification_listener_enabled", notifListenerEnabled);
            out.put("battery_optimization_ignored", batteryOptIgnored);
            out.put("power_save_mode", st.powerSaveMode);
            out.put("background_data_restricted", st.backgroundDataRestricted);
            out.put("post_notifications_granted", postNotifsGranted);
            out.put("screen_on", pm != null && pm.isInteractive());
            out.put("is_locked", km != null && km.isKeyguardLocked());
            if (ax != null) {
                ax.fillStatus(out);
            } else {
                out.put("foreground_package", PhoneAccessibilityService.lastPackage);
            }
            boolean guard = sensitiveGuardEnabled(this);
            out.put("sensitive_guard", guard);
            // Says only that a protected app is up, never what it shows.
            out.put("sensitive_app_active", ax != null
                    ? ax.sensitiveOnScreen() != null
                    : guard && SensitiveApps.isSensitive(PhoneAccessibilityService.lastPackage));
            if (inputLock.isLocked()) out.put("busy_with", "phone_" + busyWith);

            JSONArray issues = collectStatusIssues(
                    accessibilityEnabled, notifListenerEnabled, batteryOptIgnored, postNotifsGranted);
            if (issues.length() > 0) out.put("issues", issues);

            out.put("last_actions", journalJson());
            out.put("model", Build.MODEL);
            out.put("android", Build.VERSION.RELEASE);
            out.put("sdk", Build.VERSION.SDK_INT);
            return out;
        }

        if ("list_apps".equals(action)) {
            return listApps(p.optString("query", ""));
        }

        if ("open_app".equals(action)) {
            return openApp(p);
        }

        if ("open_url".equals(action)) {
            return openUrl(p);
        }

        if ("get_notifications".equals(action) || "reply_notification".equals(action)) {
            boolean reply = "reply_notification".equals(action);
            NotificationBridgeService ns = NotificationBridgeService.instance;
            if (ns == null) {
                String msg = "Notification access is not enabled for DroidPod on the phone.";
                throw reply ? BridgeException.notSent("notification_listener_disabled", msg)
                        : BridgeException.failed("notification_listener_disabled", msg);
            }
            if (reply) return ns.reply(p, p.optString(PARAM_CALLER_ID, ""));
            return ns.getNotifications(
                    p.optString("package_filter", ""),
                    p.optInt("limit", 30),
                    p.optBoolean("only_replyable", false));
        }

        if (ax == null) {
            throw BridgeException.notSent("accessibility_disabled",
                    "The DroidPod accessibility service is not enabled on the phone.");
        }

        // Reading the tree of DroidPod's own screen is allowed (the pairing code
        // is redacted); capturing its pixels or operating it is not.
        boolean readsTree = "get_tree".equals(action) || "wait".equals(action);
        if (readsTree || SCREEN_INPUTS.contains(action)) {
            ax.guardScreen(!readsTree);
        }

        if ("get_tree".equals(action)) {
            return ax.getTree(p);
        }
        if ("screenshot".equals(action)) {
            ax.guardPixels();
            return ax.takeScreenshotBase64(p.optInt("max_width", 540), p.optInt("quality", 75));
        }
        if ("wait".equals(action)) {
            return ax.waitFor(p, deadline);
        }
        if ("click".equals(action)) {
            return ax.click(p);
        }
        if ("type".equals(action)) {
            return ax.typeText(p);
        }
        if ("scroll".equals(action)) {
            return ax.scroll(p, deadline);
        }
        if ("global_action".equals(action)) {
            return ax.performGlobal(p);
        }

        throw BridgeException.notSent("unknown_action", "Unknown action: " + action);
    }

    private JSONObject listApps(String query) throws Exception {
        PackageManager pm = getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
        String q = query == null ? "" : query.trim().toLowerCase();
        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            if (!q.isEmpty() && !label.toLowerCase().contains(q) && !pkg.toLowerCase().contains(q)) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("name", label);
            item.put("package", pkg);
            arr.put(item);
        }
        JSONObject out = new JSONObject();
        out.put("count", arr.length());
        out.put("apps", arr);
        return out;
    }

    /** Launching into a dark or locked screen does nothing an agent could use. */
    private void requireUsableScreen() throws BridgeException {
        if (!PhoneAccessibilityService.wakeScreen(this)) {
            throw BridgeException.notSent("wake_failed",
                    "The screen is off and this device does not let a background service wake it.");
        }
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    /** Resolves a package name or display name to one launchable package, never guessing between several. */
    private String resolveApp(String appQuery) throws Exception {
        PackageManager pm = getPackageManager();
        String query = appQuery.trim();
        if (pm.getLaunchIntentForPackage(query) != null) return query;

        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        String q = query.toLowerCase();
        Map<String, String> exact = new LinkedHashMap<>();
        Map<String, String> partial = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(mainIntent, 0)) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            String l = label.toLowerCase();
            String k = pkg.toLowerCase();
            if (l.equals(q) || k.equals(q)) exact.put(pkg, label);
            else if (l.contains(q) || k.contains(q)) partial.put(pkg, label);
        }
        Map<String, String> pool = !exact.isEmpty() ? exact : partial;
        if (pool.isEmpty()) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        if (pool.size() > 1) {
            JSONArray candidates = new JSONArray();
            for (Map.Entry<String, String> e : pool.entrySet()) {
                if (candidates.length() >= 8) break;
                candidates.put(new JSONObject().put("name", e.getValue()).put("package", e.getKey()));
            }
            throw BridgeException.notSent("ambiguous_app", pool.size() + " apps match \"" + appQuery + "\".")
                    .put("candidates", candidates);
        }
        return pool.keySet().iterator().next();
    }

    private JSONObject openApp(JSONObject p) throws Exception {
        String appQuery = p.optString("app", "");
        if (appQuery.trim().isEmpty()) throw BridgeException.notSent("invalid_args", "app is required.");
        boolean guard = sensitiveGuardEnabled(this);
        // Checked on the request as well, so a protected package is refused
        // the same way whether or not it is installed.
        if (guard && SensitiveApps.isSensitive(appQuery.trim())) {
            throw BridgeException.blockedApp(appQuery.trim());
        }
        String targetPkg = resolveApp(appQuery);
        if (guard && SensitiveApps.isSensitive(targetPkg)) {
            throw BridgeException.blockedApp(targetPkg);
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(targetPkg);
        if (launch == null) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(launch);
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("package", targetPkg);
        if (ax != null) {
            // startActivity only queues the launch; say whether the app really came up.
            out.put("launched", ax.waitForForeground(targetPkg, 4000));
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    /** Actions that capture or touch whatever is on screen right now. */
    private static final Set<String> SCREEN_INPUTS = new HashSet<>(Arrays.asList(
            "screenshot", "click", "type", "scroll"));

    private static final Set<String> BLOCKED_SCHEMES = new HashSet<>(Arrays.asList(
            "intent", "android-app", "file", "content", "javascript", "data", "about", "blob"));

    private JSONObject openUrl(JSONObject p) throws Exception {
        String url = p.optString("url", "").trim();
        if (url.isEmpty()) throw BridgeException.notSent("invalid_args", "url is required.");
        // Uri.parse, never Intent.parseUri: an intent: URL could name any
        // component and carry arbitrary extras.
        Uri uri = Uri.parse(url).normalizeScheme();
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw BridgeException.notSent("invalid_url", "The URL needs a scheme, such as https://.");
        }
        if (BLOCKED_SCHEMES.contains(scheme)) {
            throw BridgeException.notSent("blocked_scheme", "The " + scheme + ": scheme is never opened.");
        }
        boolean web = "http".equals(scheme) || "https".equals(scheme);
        if (web && (uri.getHost() == null || uri.getHost().isEmpty())) {
            throw BridgeException.notSent("invalid_url", "The URL has no host.");
        }
        if (!web && !p.optBoolean("allow_deep_link", false)) {
            throw BridgeException.notSent("deep_link_not_allowed",
                    "Only http and https open by default; " + scheme + ": needs allow_deep_link.");
        }
        Intent view = new Intent(Intent.ACTION_VIEW, uri);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (sensitiveGuardEnabled(this)) {
            // A link can be a side door into a protected app.
            ResolveInfo handler = getPackageManager().resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
            if (handler != null && handler.activityInfo != null
                    && SensitiveApps.isSensitive(handler.activityInfo.packageName)) {
                throw BridgeException.blockedApp(handler.activityInfo.packageName);
            }
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        try {
            startActivity(view);
        } catch (ActivityNotFoundException e) {
            throw BridgeException.notSent("no_handler", "No app on the phone opens " + scheme + ": links.");
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        if (ax != null) {
            ax.waitForChange(before, 2500);
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "DroidPod", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            NotificationChannel alerts = new NotificationChannel(
                    ALERT_CHANNEL_ID, "DroidPod Alerts", NotificationManager.IMPORTANCE_DEFAULT);
            alerts.setDescription("Connectivity, battery restriction, and Tailscale key expiry warnings");
            nm.createNotificationChannel(alerts);
        }
    }

    private static PendingIntent launchMainIntent(Context ctx) {
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("DroidPod")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_droidpod)
                .setContentIntent(launchMainIntent(this))
                .setOngoing(true)
                .build();
    }

    /**
     * Posts or clears a heads-up alert notification when a condition can cut
     * off DroidPod while the app is not open on screen.
     */
    public static void refreshAlertNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean setupDone = sp.getBoolean(KEY_SETUP_COMPLETED, false);
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());

            BridgeState st = BridgeState.get();
            String key = "";
            String title = "";
            String body = "";

            if (st.tsKeyExpired) {
                key = "key_expired";
                title = "Tailscale key expired";
                body = "Sign in again and disable key expiry in the Tailscale admin console.";
            } else if (setupDone && !st.funnelReady && !st.authUrl.isEmpty()) {
                key = "needs_login:" + st.authUrl;
                title = "Tailscale sign-in required";
                body = "Open DroidPod to reconnect this phone to your tailnet.";
            } else if (setupDone && !batteryOk) {
                key = "battery_opt";
                title = "Battery optimization is on";
                body = "Set DroidPod battery usage to Unrestricted so Android does not stop it.";
            } else if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
                int days = daysUntilKeyExpiry();
                key = "key_expiring:" + days;
                title = "Tailscale key expires soon";
                body = (days <= 1 ? "Expires within 24 hours." : "Expires in " + days + " days.")
                        + " Disable key expiry in the Tailscale admin console.";
            } else if (!st.recentBackgroundKillNotice.isEmpty()) {
                key = "bg_kill:" + st.recentBackgroundKillNotice;
                title = "DroidPod was stopped by Android";
                body = st.recentBackgroundKillNotice;
            }

            if (key.isEmpty()) {
                if (!lastAlertKey.isEmpty()) {
                    lastAlertKey = "";
                    nm.cancel(ALERT_NOTIFICATION_ID);
                }
                return;
            }
            if (key.equals(lastAlertKey)) return;
            lastAlertKey = key;

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, ALERT_CHANNEL_ID)
                    : new Notification.Builder(ctx);
            Notification alert = b.setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setSmallIcon(R.drawable.ic_stat_droidpod)
                    .setContentIntent(launchMainIntent(ctx))
                    .setAutoCancel(true)
                    .build();
            nm.notify(ALERT_NOTIFICATION_ID, alert);
        } catch (Exception e) {
            Log.w(TAG, "refreshAlertNotification failed: " + e.getClass().getSimpleName());
        }
    }

    private void updateStatus(String status) {
        if (status.equals(BridgeState.get().lastStatus)) return;
        BridgeState.update(bs -> bs.lastStatus = status);
        postStatus();
    }

    /** Shows the current status, or the pause notice while paused, in the ongoing notification. */
    private void postStatus() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(1, buildNotification(isPaused(this) ? PAUSED_STATUS : BridgeState.get().lastStatus));
        }
    }

    private boolean postNotificationsGranted() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private static JSONArray collectStatusIssues(
            boolean accessibilityEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted) throws Exception {
        JSONArray issues = new JSONArray();
        if (!accessibilityEnabled) {
            issues.put(issueJson("accessibility_disabled",
                    "Enable DroidPod under Settings > Accessibility (on Android 13+, first open App info > menu > Allow restricted settings)."));
        }
        if (!notifListenerEnabled) {
            issues.put(issueJson("notification_listener_disabled",
                    "Enable Notification access for DroidPod under Settings > Notifications > Notification access."));
        }
        if (!batteryOptIgnored) {
            issues.put(issueJson("battery_optimization_active",
                    "Set DroidPod battery usage to Unrestricted under Settings > Apps > DroidPod > Battery so Android does not stop it in the background."));
        }
        BridgeState st = BridgeState.get();
        if (st.tsKeyExpired) {
            issues.put(issueJson("tailscale_key_expired",
                    "The Tailscale node key expired. Open DroidPod to sign in again and disable key expiry in the Tailscale admin console."));
        } else if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = daysUntilKeyExpiry();
            issues.put(issueJson("tailscale_key_expiring_soon",
                    "Tailscale node key expires in " + days + " day(s). Disable key expiry for this device in the Tailscale admin console."));
        }
        if (!st.recentBackgroundKillNotice.isEmpty()) {
            issues.put(issueJson("background_kill_detected", st.recentBackgroundKillNotice));
        }
        if (!postNotifsGranted) {
            issues.put(issueJson("post_notifications_denied",
                    "Allow notifications for DroidPod under Settings > Apps > DroidPod > Notifications so the foreground service status stays visible."));
        }
        if (!st.setupError.isEmpty()) {
            issues.put(issueJson("tailscale_setup_incomplete",
                    "Finish Tailscale setup in the DroidPod app: " + st.setupError));
        }
        return issues;
    }

    private static JSONObject issueJson(String code, String userAction) throws Exception {
        return new JSONObject().put("code", code).put("user_action", userAction);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        BridgeState.update(bs -> {
            bs.serviceRunning = false;
            bs.clientCount = -1;
            bs.funnelReady = false;
        });
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
            networkCallback = null;
        }
        if (powerReceiver != null) {
            try {
                unregisterReceiver(powerReceiver);
            } catch (Exception ignored) {
            }
            powerReceiver = null;
        }
        monitorScheduler.shutdownNow();
        restartTsProcess();
        try {
            if (rpcServer != null) rpcServer.close();
        } catch (Exception ignored) {
        }
        rpcPool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
