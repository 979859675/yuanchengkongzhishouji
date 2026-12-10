package me.hyunseob.droidpod;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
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
    public static final String CHANNEL_ID = "droidpod_channel";
    private static final int LOCAL_RPC_PORT = 18787;
    /** tsfunnel's loopback control API (connected clients, revoke, pause). */
    private static final int LOCAL_CONTROL_PORT = 18788;
    private static final String PAUSED_STATUS = "Paused. Remote access is off until you resume.";

    public static volatile boolean funnelReady = false;
    public static volatile String mcpUrl = "";
    public static volatile String authUrl = "";
    public static volatile String lastStatus = "Starting…";
    /** Non-empty while tsnet reports that Funnel, MagicDNS or HTTPS is not enabled for this tailnet. */
    public static volatile String setupError = "";
    /** Tailscale admin link that enables Funnel for this node, when control offers one. */
    public static volatile String funnelHelpUrl = "";
    public static volatile boolean certProvisioning = false;
    /** SystemClock.elapsedRealtime() when the current ACME certificate request started, or 0. */
    public static volatile long certProvisioningSince = 0L;
    /** True while a BridgeService instance is alive in this process. */
    public static volatile boolean serviceRunning = false;
    /** Clients holding a token, as last reported by tsfunnel; -1 while it cannot be asked. */
    public static volatile int clientCount = -1;
    /** Display names of those clients, comma separated. */
    public static volatile String clientNames = "";
    /** The last webhook delivery in words, for the app's status line; empty before the first one. */
    public static volatile String webhookLast = "";
    public static volatile boolean webhookLastOk = true;

    private static volatile BridgeService instance;
    /**
     * Shared by this process and the tsfunnel child it launches, and new on
     * every app start. It authenticates both directions of the loopback link.
     */
    private static final String localSecret = randomHex(24);
    private static final ExecutorService controlPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-control");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean controlSyncQueued = new AtomicBoolean();
    private static volatile Pattern pairingCodePattern;
    /** The saved webhook URL and signing secret, blanked out of DroidPod's own screen like the code. */
    private static volatile String[] webhookRedactions = new String[0];
    /** Which delivery {@link #webhookLast} describes, so a poll does not repeat an old one. */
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

    /** Longest a single RPC may run. tsfunnel's HTTP timeout is this plus 5 seconds. */
    private static final long MAX_BUDGET_MS = 15000;
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList(
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification"));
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

    private static final Pattern LOGIN_URL_PATTERN = Pattern.compile("(https://login\\.tailscale\\.com/a/\\S+)");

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
            funnelReady = false;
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
        webhookLast = "";
        webhookLastOk = true;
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
     * @return whether the receiver accepted it; {@link #webhookLast} says what happened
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
        webhookLastOk = ok;
        webhookLast = line;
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

    /** Refreshes {@link #clientCount} in the background; at most one refresh waits at a time. */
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
            JSONArray clients = st.optJSONArray("clients");
            for (int i = 0; clients != null && i < clients.length(); i++) {
                String name = clients.getJSONObject(i).optString("client_name", "").trim();
                if (name.isEmpty()) continue;
                if (names.length() > 0) names.append(", ");
                names.append(name);
            }
            clientNames = names.toString();
            clientCount = st.optInt("client_count", 0);
            JSONObject hook = st.optJSONObject("webhook");
            JSONObject last = hook == null ? null : hook.optJSONObject("last");
            // Only notification deliveries are picked up here: a test reports
            // its own result, with more detail, in sendTestWebhook.
            if (last != null && "notification".equals(last.optString("event"))
                    && last.optLong("at") != webhookLastAt) {
                webhookLastAt = last.optLong("at");
                webhookLastOk = last.optBoolean("ok", false);
                webhookLast = describeDelivery("notification", webhookLastOk, last.optInt("status", 0),
                        last.optString("error", ""), webhookLastAt);
            }
        } catch (Exception e) {
            // tsfunnel is starting or restarting; the next poll asks again.
            clientCount = -1;
            clientNames = "";
        }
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
        clientCount = 0;
        clientNames = "";
        return res.optInt("revoked_clients", 0);
    }

    /** A control call that must answer 200. */
    private static JSONObject control(String method, String path, JSONObject body) throws Exception {
        JSONObject res = controlCall(method, path, body, 4000);
        int status = res.optInt("http_status", 0);
        if (status != 200) throw new IOException("control " + path + " answered " + status);
        return res;
    }

    /** Calls tsfunnel's control API and returns its JSON answer, with the HTTP status as http_status. */
    private static JSONObject controlCall(String method, String path, JSONObject body, int readTimeoutMs)
            throws Exception {
        URL url = new URL("http://127.0.0.1:" + LOCAL_CONTROL_PORT + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(1500);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod(method);
            c.setRequestProperty("X-Local-Secret", localSecret);
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(payload);
                }
            }
            int status = c.getResponseCode();
            InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream is = in) {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = is.read(chunk)) != -1) buf.write(chunk, 0, n);
                }
            }
            String text = buf.toString(StandardCharsets.UTF_8.name());
            JSONObject res = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
            return res.put("http_status", status);
        } finally {
            c.disconnect();
        }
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
        serviceRunning = true;
        instance = this;
        getPairingCode(this);
        webhookUrl(this);
        if (isPaused(this)) postStatus();
        startLocalRpcServer();
        startTsFunnelSupervisor();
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
                mcpUrl = "";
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

    private void startLocalRpcServer() {
        Thread t = new Thread(() -> {
            try {
                rpcServer = new ServerSocket(LOCAL_RPC_PORT, 16, InetAddress.getByName("127.0.0.1"));
                Log.i(TAG, "Local RPC server listening on 127.0.0.1:" + LOCAL_RPC_PORT);
                while (running) {
                    Socket sock = rpcServer.accept();
                    rpcPool.execute(() -> handleLocalHttp(sock));
                }
            } catch (Exception e) {
                if (running) Log.e(TAG, "Local RPC server error", e);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void handleLocalHttp(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String headerBlock = readHeaderBlock(in);
            if (headerBlock == null || headerBlock.isEmpty()) return;

            String[] lines = headerBlock.split("\r\n");
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) {
                    headers.put(lines[i].substring(0, idx).trim().toLowerCase(), lines[i].substring(idx + 1).trim());
                }
            }

            if (!localSecret.equals(headers.get("x-local-secret"))) {
                writeHttpJson(out, 401, "{\"ok\":false,\"error\":\"unauthorized\"}");
                return;
            }

            int contentLen = 0;
            try {
                contentLen = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (Exception ignored) {
            }
            byte[] bodyBytes = readExact(in, contentLen);
            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);

            JSONObject resp = new JSONObject();
            try {
                JSONObject req = new JSONObject(bodyStr);
                String action = req.optString("action", "");
                JSONObject params = req.optJSONObject("params");
                if (params == null) params = new JSONObject();
                long budget = Math.max(1000, Math.min(req.optLong("deadline_ms", MAX_BUDGET_MS), MAX_BUDGET_MS));
                JSONObject result = dispatch(action, params, SystemClock.uptimeMillis() + budget);
                resp.put("ok", true);
                resp.put("result", result);
            } catch (Exception e) {
                resp.put("ok", false);
                resp.put("error_code", "bad_request");
                resp.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
            }
            writeHttpJson(out, 200, resp.toString());
        } catch (Exception e) {
            Log.e(TAG, "handleLocalHttp error", e);
        }
    }

    private String readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = 0;
            if (buf.size() > 32768) throw new IOException("Header too large");
        }
        return buf.toString(StandardCharsets.UTF_8.name());
    }

    private byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[Math.max(0, len)];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) break;
            off += n;
        }
        return buf;
    }

    private void writeHttpJson(OutputStream out, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + status + " OK\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void startTsFunnelSupervisor() {
        Thread t = new Thread(() -> {
            while (running) {
                funnelReady = false;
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
                    if (authKey != null && !authKey.isEmpty()) {
                        env.put("TS_AUTHKEY", authKey);
                    }

                    authUrl = "";
                    setupError = "";
                    funnelHelpUrl = "";
                    certProvisioning = false;
                    certProvisioningSince = 0L;
                    updateStatus("Starting Tailscale as \"" + hostname + "\"…");
                    Log.i(TAG, "Launching " + bin.getAbsolutePath() + " hostname=" + hostname + " mode=" + mode);
                    Process proc = pb.start();
                    tsProcess = proc;

                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            Log.i(TAG, "[tsfunnel] " + line);
                            handleTsLine(line);
                        }
                    }
                    int code = proc.waitFor();
                    funnelReady = false;
                    certProvisioning = false;
                    certProvisioningSince = 0L;
                    updateStatus("Tailscale process stopped (" + code + "). Restarting…");
                } catch (Exception e) {
                    funnelReady = false;
                    Log.e(TAG, "tsfunnel supervisor error", e);
                    updateStatus("Error: " + e.getMessage());
                }
                sleepMs(3000);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Turns tsfunnel's marker log lines into the state the UI shows. */
    private void handleTsLine(String line) {
        String v;
        if ((v = marker(line, "FUNNEL_HELP_URL=")) != null) {
            funnelHelpUrl = v;
        } else if ((v = marker(line, "FUNNEL_ERROR=")) != null) {
            setupError = v;
            updateStatus("Funnel is not enabled for this tailnet yet.");
        } else if ((v = marker(line, "TAILNET_ERROR=")) != null) {
            setupError = v;
            updateStatus("MagicDNS and HTTPS certificates are not enabled for this tailnet yet.");
        } else if (line.contains("FUNNEL_LISTENING") || line.contains("TAILNET_LISTENING")) {
            setupError = "";
            funnelHelpUrl = "";
        } else if ((v = marker(line, "MCP_URL=")) != null) {
            mcpUrl = v;
            authUrl = "";
            updateStatus(MODE_TAILNET.equals(networkMode(this))
                    ? "Joined the tailnet. Starting the Tailnet-only listener…"
                    : "Joined the tailnet. Opening Funnel…");
        } else if (marker(line, "CERT_PROVISIONING=") != null) {
            certProvisioning = true;
            if (certProvisioningSince == 0L) certProvisioningSince = SystemClock.elapsedRealtime();
            updateStatus("Getting a Let's Encrypt certificate… The first time can take a minute.");
        } else if ((v = marker(line, "CERT_ERROR=")) != null) {
            updateStatus("Certificate request failed, retrying: " + v);
        } else if (marker(line, "CERT_READY=") != null) {
            certProvisioning = false;
            certProvisioningSince = 0L;
        } else if (line.contains("READY Funnel listening")) {
            funnelReady = true;
            authUrl = "";
            updateStatus("Serving MCP over Tailscale Funnel.");
        } else if (line.contains("READY Tailnet-only listening")) {
            funnelReady = true;
            authUrl = "";
            updateStatus("Serving MCP on your Tailnet only.");
        } else {
            Matcher m = LOGIN_URL_PATTERN.matcher(line);
            if (m.find() && !funnelReady) {
                authUrl = m.group(1);
                updateStatus("Sign in to Tailscale to bring this phone online.");
            }
        }
    }

    private static String marker(String line, String key) {
        int i = line.indexOf(key);
        return i < 0 ? null : line.substring(i + key.length()).trim();
    }

    /**
     * Runs one RPC and always answers with a result object: failures are
     * structured (outcome / error_code) rather than thrown, so the MCP client
     * can tell "nothing happened" from "something may have happened".
     */
    private JSONObject dispatch(String action, JSONObject p, long deadline) {
        // tsfunnel already refuses everything while paused; this holds even if
        // the two ever disagree. Only the consent page's code lookup passes,
        // and tsfunnel does not approve anything while paused either.
        if (isPaused(this) && !"pairing_code".equals(action)) {
            return BridgeException.guarded("paused", "DroidPod is paused on the phone.").toJson(true);
        }
        if (!MUTATING.contains(action)) {
            try {
                return dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                return failure(e, p, false);
            } catch (Throwable t) {
                Log.e(TAG, "RPC " + action + " failed", t);
                return BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            }
        }

        if (!inputLock.tryLock()) {
            return BridgeException.notSent("busy",
                    "Another input (phone_" + busyWith + ") is still running on the phone.").toJson(true);
        }
        JournalEntry entry = journalBegin(action, p);
        JSONObject result;
        try {
            busyWith = action;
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
        journalEnd(entry, result);
        return result;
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
            boolean accessibilityEnabled = ax != null;
            boolean notifListenerEnabled = NotificationBridgeService.instance != null;
            boolean batteryOptIgnored = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            boolean postNotifsGranted = postNotificationsGranted();

            JSONObject out = new JSONObject();
            out.put("standalone_on_phone", true);
            out.put("funnel_ready", funnelReady);
            out.put("network_mode", networkMode(this));
            out.put("mcp_url", mcpUrl);
            out.put("accessibility_enabled", accessibilityEnabled);
            out.put("notification_listener_enabled", notifListenerEnabled);
            out.put("battery_optimization_ignored", batteryOptIgnored);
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
            if (reply) return ns.reply(p);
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
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "DroidPod", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("DroidPod")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_droidpod)
                .setOngoing(true)
                .build();
    }

    private void updateStatus(String status) {
        if (status.equals(lastStatus)) return;
        lastStatus = status;
        postStatus();
    }

    /** Shows the current status, or the pause notice while paused, in the ongoing notification. */
    private void postStatus() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(1, buildNotification(isPaused(this) ? PAUSED_STATUS : lastStatus));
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
        if (!postNotifsGranted) {
            issues.put(issueJson("post_notifications_denied",
                    "Allow notifications for DroidPod under Settings > Apps > DroidPod > Notifications so the foreground service status stays visible."));
        }
        if (!setupError.isEmpty()) {
            issues.put(issueJson("tailscale_setup_incomplete",
                    "Finish Tailscale setup in the DroidPod app: " + setupError));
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
        serviceRunning = false;
        if (instance == this) instance = null;
        clientCount = -1;
        funnelReady = false;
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
