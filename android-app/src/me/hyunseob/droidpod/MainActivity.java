package me.hyunseob.droidpod;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int BG = 0xFF0E1116;
    private static final int CARD = 0xFF161B22;
    private static final int STROKE = 0xFF262D38;
    private static final int TEXT = 0xFFE6EDF3;
    private static final int TEXT_DIM = 0xFF8B949E;
    private static final int GREEN = 0xFF3FB950;
    private static final int AMBER = 0xFFD29922;
    private static final int GRAY = 0xFF8B949E;
    private static final int BUTTON = 0xFF21262D;
    private static final int BUTTON_STROKE = 0xFF30363D;
    private static final int PRIMARY = 0xFF238636;

    private static final int DONE = 0;
    private static final int TODO = 1;
    private static final int WAITING = 2;

    private static final int REQ_NOTIFICATIONS = 1001;
    /** Where MagicDNS and HTTPS certificates are switched on; also the fallback when control gave no Funnel link. */
    private static final String DNS_SETTINGS_URL = "https://login.tailscale.com/admin/dns";
    private static final int HINT = 0xFF6E7681;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int refreshTick;
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            // The client count lives in tsfunnel; ask for it every few seconds.
            if (refreshTick++ % 3 == 0) BridgeService.pollControl(MainActivity.this);
            updateUi();
            handler.postDelayed(this, 1000);
        }
    };

    private TextView badge;
    private Button pauseButton;
    private TextView statusText;
    private TextView clientsText;
    private Button revokeButton;
    private TextView urlText;
    private Button copyUrlButton;
    private Button shareButton;
    private TextView codeText;
    private TextView setupCount;
    private View restrictedHint;
    private Step notifStep;
    private Step accessStep;
    private Step listenerStep;
    private Step batteryStep;
    private Step tailscaleStep;
    private EditText hostInput;
    private ScrollView scroll;
    private int keyboardHeight;
    private Button modeFunnelButton;
    private Button modeTailnetButton;
    private EditText webhookUrlInput;
    private EditText webhookSecretInput;
    private EditText webhookPackagesInput;
    private Button webhookTestButton;
    private TextView webhookStatus;
    private boolean webhookTesting;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        // The recents thumbnail would show the pairing code to anything that
        // can capture the screen while the app switcher is open.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // targetSdk 35+ draws edge to edge. The top and side insets pad the ScrollView,
        // which clips there, so scrolled content never shows through the status bar;
        // the bottom inset (gesture bar, keyboard) only extends the scrollable area.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left;
                t = i.top;
                r = i.right;
                b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, 0);
            root.setPadding(dp(20), dp(24), dp(20), dp(32) + b);
            // Before API 30 the keyboard is only told apart from the gesture bar by its size.
            keyboardHeight = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom : (b > dp(160) ? b : 0);
            revealFocusedField();
            return insets;
        });
        root.setPadding(dp(20), dp(24), dp(20), dp(32));

        root.addView(text("DroidPod", 24, TEXT, true));
        TextView subtitle = text("Remote MCP server running on this phone", 13, TEXT_DIM, false);
        root.addView(subtitle, topMargin(2));

        root.addView(buildConnectionCard(), topMargin(20));
        root.addView(buildAccessCard(), topMargin(12));
        root.addView(buildSetupCard(), topMargin(12));
        root.addView(buildTailscaleCard(), topMargin(12));
        root.addView(buildWebhookCard(), topMargin(12));

        setContentView(scroll);
        handleIncomingIntent(getIntent());
        BridgeService.ensureStarted(this);
        updateUi();
    }

    // ---- Cards ------------------------------------------------------------

    private View buildConnectionCard() {
        LinearLayout card = card();

        badge = new TextView(this);
        badge.setTextSize(11);
        badge.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        badge.setLetterSpacing(0.06f);
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));

        pauseButton = button("Pause", false);
        pauseButton.setOnClickListener(v -> togglePause());

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(badge, wrap());
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));
        top.addView(pauseButton, wrap());
        card.addView(top);

        statusText = text("", 14, TEXT, false);
        statusText.setLineSpacing(dp(2), 1f);
        card.addView(statusText, topMargin(12));

        card.addView(label("MCP URL"), topMargin(20));
        urlText = text("", 14, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        card.addView(urlText, topMargin(6));

        copyUrlButton = button("Copy URL", false);
        copyUrlButton.setOnClickListener(v -> copy("MCP URL", BridgeService.mcpUrl, false));
        shareButton = button("Share", false);
        shareButton.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, BridgeService.mcpUrl);
            startActivity(Intent.createChooser(send, "Share MCP URL"));
        });
        card.addView(buttonRow(copyUrlButton, shareButton), topMargin(12));

        addDivider(card, 20);

        card.addView(label("PAIRING CODE"), topMargin(20));
        codeText = text("", 28, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.04f);
        // Keeps the code out of accessibility trees that skip unimportant
        // views. DroidPod's own service sees those too, so it also redacts the
        // code from everything it reads (PhoneAccessibilityService.ownSafe).
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(codeText, topMargin(4));

        Button copyCode = button("Copy", false);
        copyCode.setOnClickListener(v -> copy("Pairing code", BridgeService.getPairingCode(this), true));
        Button regenerate = button("Regenerate", false);
        regenerate.setOnClickListener(v -> {
            BridgeService.rotatePairingCode(this);
            updateUi();
            Toast.makeText(this, "New pairing code. The old one no longer works.", Toast.LENGTH_SHORT).show();
        });
        card.addView(buttonRow(copyCode, regenerate), topMargin(10));

        TextView hint = text("A client asks for this code the first time it connects. "
                + "Clients that are already connected keep working after you regenerate it.", 12, TEXT_DIM, false);
        hint.setLineSpacing(dp(2), 1f);
        card.addView(hint, topMargin(12));
        return card;
    }

    private View buildAccessCard() {
        LinearLayout card = card();
        card.addView(text("Access & Protection", 16, TEXT, true));

        clientsText = text("", 12, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = button("Revoke All", false);
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        card.addView(settingRow("Connected clients", clientsText, revokeButton), topMargin(16));

        addDivider(card, 16);

        TextView guardDesc = text("Blocks banking, 2FA authenticators, password managers, and wallets",
                12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        Switch guard = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        guard.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guard.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guard.setChecked(BridgeService.sensitiveGuardEnabled(this));
        guard.setOnCheckedChangeListener((v, on) -> {
            BridgeService.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? "Sensitive apps are protected."
                    : "Sensitive apps are no longer protected.", Toast.LENGTH_SHORT).show();
        });
        guard.setContentDescription("Protect sensitive apps");
        card.addView(settingRow("Protect sensitive apps", guardDesc, guard), topMargin(16));
        return card;
    }

    /** A title and a line of detail on the left, one control on the right. */
    private View settingRow(String title, TextView detail, View control) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 14, TEXT, true));
        col.addView(detail, topMargin(2));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams clp = wrap();
        clp.leftMargin = dp(12);
        row.addView(control, clp);
        return row;
    }

    private void addDivider(LinearLayout card, int topDp) {
        View divider = new View(this);
        divider.setBackgroundColor(STROKE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(topDp);
        card.addView(divider, lp);
    }

    private View buildSetupCard() {
        LinearLayout card = card();

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text("Setup", 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setupCount = text("", 12, TEXT_DIM, false);
        header.addView(setupCount);
        card.addView(header);

        restrictedHint = buildRestrictedHint();
        card.addView(restrictedHint, topMargin(14));

        notifStep = new Step("Notifications");
        accessStep = new Step("Accessibility service");
        listenerStep = new Step("Notification access");
        batteryStep = new Step("Battery optimization");
        tailscaleStep = new Step("Tailscale & Funnel");
        for (Step s : new Step[] {notifStep, accessStep, listenerStep, batteryStep, tailscaleStep}) {
            card.addView(s.view, topMargin(16));
        }
        return card;
    }

    private View buildRestrictedHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(withAlpha(AMBER, 0x14));
        bg.setStroke(dp(1), withAlpha(AMBER, 0x59));
        box.setBackground(bg);

        box.addView(text("Allow restricted settings first", 14, TEXT, true));
        TextView body = text("Android blocks Accessibility and Notification access for apps installed "
                + "outside the Play Store. Open App info, open the three-dot menu in the top right, then choose "
                + "Allow restricted settings. If the option is missing, try turning Accessibility on once and come back.",
                12, TEXT_DIM, false);
        body.setLineSpacing(dp(2), 1f);
        box.addView(body, topMargin(4));
        Button open = button("Open App Info", false);
        open.setOnClickListener(v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null));
        box.addView(open, topMargin(10, true));
        return box;
    }

    private View buildTailscaleCard() {
        LinearLayout card = card();
        card.addView(label("NETWORK MODE"));

        modeFunnelButton = button("Public Funnel", false);
        modeFunnelButton.setOnClickListener(v -> switchMode(BridgeService.MODE_FUNNEL));
        modeTailnetButton = button("Tailnet Only", false);
        modeTailnetButton.setOnClickListener(v -> switchMode(BridgeService.MODE_TAILNET));
        LinearLayout modes = new LinearLayout(this);
        modes.addView(modeFunnelButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(8);
        modes.addView(modeTailnetButton, mlp);
        card.addView(modes, topMargin(8));

        TextView modeHint = text("Public Funnel: for Claude, ChatGPT, Meta Muse · "
                + "Tailnet Only: private to your Tailscale devices", 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        card.addView(modeHint, topMargin(10));

        addDivider(card, 16);
        card.addView(label("TAILSCALE HOSTNAME"), topMargin(16));

        SharedPreferences sp = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);
        hostInput = field(sp.getString(BridgeService.KEY_HOSTNAME, BridgeService.DEFAULT_HOSTNAME), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        Button save = button("Save & Restart", false);
        save.setOnClickListener(v -> saveHostname());

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(hostInput, new LinearLayout.LayoutParams(0, dp(40), 1f));
        LinearLayout.LayoutParams blp = wrap();
        blp.leftMargin = dp(8);
        row.addView(save, blp);
        card.addView(row, topMargin(8));
        return card;
    }

    private View buildWebhookCard() {
        LinearLayout card = card();
        card.addView(text("Notifications Webhook", 16, TEXT, true));
        TextView desc = text("Sends each new notification to your server as JSON. "
                + "The URL can be public or a device on your tailnet.", 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        card.addView(label("WEBHOOK URL"), topMargin(16));
        // A webhook URL often carries a token. The visible-password type keeps
        // it readable here while the accessibility service treats it like any
        // password field and never reads it back to a remote client.
        webhookUrlInput = field(BridgeService.webhookUrl(this), "https://example.com/hook",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(webhookUrlInput, fieldParams());

        card.addView(label("SIGNING SECRET (OPTIONAL)"), topMargin(14));
        webhookSecretInput = field(BridgeService.webhookSecret(this), "Signs each delivery",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        card.addView(webhookSecretInput, fieldParams());

        card.addView(label("APPS (OPTIONAL)"), topMargin(14));
        webhookPackagesInput = field(BridgeService.webhookPackages(this), "com.whatsapp, com.kakao.talk",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(webhookPackagesInput, fieldParams());
        card.addView(text("Blank sends every app that Sensitive App Guard allows.", 12, TEXT_DIM, false),
                topMargin(6));

        Button save = button("Save", false);
        save.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button("Send Test", false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        card.addView(buttonRow(save, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        card.addView(webhookStatus, topMargin(10));
        return card;
    }

    private EditText field(String value, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(HINT);
        e.setTextColor(TEXT);
        e.setTextSize(14);
        // After setInputType: a password type would otherwise reset the typeface.
        e.setTypeface(Typeface.MONOSPACE);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(40));
        e.setMinimumHeight(dp(40));
        if (Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setOnFocusChangeListener((v, focused) -> {
            if (focused) revealFocusedField();
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(BG);
        bg.setStroke(dp(1), BUTTON_STROKE);
        e.setBackground(bg);
        return e;
    }

    /**
     * Scrolls the field being edited clear of the keyboard. The window draws
     * edge to edge, so the keyboard covers the ScrollView instead of resizing
     * it, and the ScrollView does not know that part of it is hidden.
     */
    private void revealFocusedField() {
        if (keyboardHeight <= 0) return;
        scroll.post(() -> {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText) || keyboardHeight <= 0) return;
            Rect r = new Rect(0, 0, focused.getWidth(), focused.getHeight());
            scroll.offsetDescendantRectToMyCoords(focused, r);
            // Room for the field's label above it and a margin below it.
            int top = scroll.getScrollY() + scroll.getPaddingTop() + dp(36);
            int bottom = scroll.getScrollY() + scroll.getHeight() - keyboardHeight - dp(16);
            if (r.bottom > bottom) {
                scroll.smoothScrollBy(0, r.bottom - bottom);
            } else if (r.top < top) {
                scroll.smoothScrollBy(0, r.top - top);
            }
        });
    }

    private LinearLayout.LayoutParams fieldParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        lp.topMargin = dp(6);
        return lp;
    }

    // ---- State ------------------------------------------------------------

    private void updateUi() {
        String authUrl = BridgeService.authUrl;
        String setupError = BridgeService.setupError;
        boolean tailnetOnly = BridgeService.MODE_TAILNET.equals(BridgeService.networkMode(this));
        boolean live = BridgeService.funnelReady;
        boolean needsLogin = !live && !authUrl.isEmpty();
        boolean needsFunnel = !live && !needsLogin && !setupError.isEmpty();
        boolean paused = BridgeService.isPaused(this);

        // Signing in and enabling Funnel still need doing while paused, so
        // those states keep their badge; a server that is up shows PAUSED.
        if (paused && !needsLogin && !needsFunnel) {
            setBadge("PAUSED", AMBER);
        } else if (live) {
            setBadge("LIVE", GREEN);
        } else if (needsLogin) {
            setBadge("LOGIN REQUIRED", AMBER);
        } else if (needsFunnel) {
            setBadge(tailnetOnly ? "HTTPS SETUP" : "FUNNEL SETUP", AMBER);
        } else {
            setBadge("STARTING", GRAY);
        }
        setText(statusText, paused
                ? "Paused. Clients cannot connect to or control this phone until you resume."
                : BridgeService.lastStatus);
        setText(pauseButton, paused ? "Resume" : "Pause");
        styleButton(pauseButton, paused);

        int clients = BridgeService.clientCount;
        String names = BridgeService.clientNames;
        setText(clientsText, clients < 0 ? "Checking…"
                : clients + " connected" + (names.isEmpty() ? "" : " · " + names));
        setEnabled(revokeButton, clients > 0);

        String url = BridgeService.mcpUrl;
        boolean hasUrl = !url.isEmpty();
        setText(urlText, hasUrl ? url : "Appears once Tailscale is connected");
        urlText.setTextColor(hasUrl ? TEXT : TEXT_DIM);
        setEnabled(copyUrlButton, hasUrl);
        setEnabled(shareButton, hasUrl);

        String code = BridgeService.getPairingCode(this);
        setText(codeText, code.substring(0, 3) + " " + code.substring(3));

        boolean notifOk = notificationsAllowed();
        boolean accessOk = PhoneAccessibilityService.instance != null;
        boolean listenerOk = NotificationBridgeService.instance != null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());

        restrictedHint.setVisibility(
                Build.VERSION.SDK_INT >= 33 && (!accessOk || !listenerOk) ? View.VISIBLE : View.GONE);

        notifStep.set(notifOk ? DONE : TODO,
                "Shows the status notification that keeps the server alive.",
                "Allow", false, this::requestNotifications);
        accessStep.set(accessOk ? DONE : TODO,
                "Lets clients read the screen and tap. Turn on DroidPod Accessibility.",
                "Open Accessibility Settings", false,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null));
        listenerStep.set(listenerOk ? DONE : TODO,
                "Lets clients read notifications and reply. Turn on DroidPod Notifications.",
                "Open Notification Access", false,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null));
        batteryStep.set(batteryOk ? DONE : TODO,
                "Stops Android from pausing the server in the background.",
                "Allow Background Use", false, this::requestBatteryExemption);

        styleButton(modeFunnelButton, !tailnetOnly);
        styleButton(modeTailnetButton, tailnetOnly);
        updateWebhookStatus(paused);

        tailscaleStep.setTitle(tailnetOnly ? "Tailscale (Tailnet only)" : "Tailscale & Funnel");
        if (live) {
            tailscaleStep.set(DONE, null, null, false, null);
        } else if (needsLogin) {
            tailscaleStep.set(TODO, "Sign in to add this phone to your tailnet.",
                    "Open Tailscale Login", true, () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)), null));
        } else if (needsFunnel && tailnetOnly) {
            tailscaleStep.set(TODO, "MagicDNS or HTTPS certificates are off for this tailnet. "
                            + "Enable both in the Tailscale admin console.", "Open DNS Settings", true,
                    () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(DNS_SETTINGS_URL)), null));
        } else if (needsFunnel) {
            String helpUrl = BridgeService.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            String why = setupError.contains("HTTPS")
                    ? "HTTPS certificates are off for this tailnet. Enable HTTPS and Funnel in the Tailscale admin console."
                    : "Funnel is not allowed for this device yet. Enable it in the Tailscale admin console.";
            tailscaleStep.set(TODO, why, "Open Funnel Settings", true,
                    () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(target)), null));
        } else {
            tailscaleStep.set(WAITING, BridgeService.certProvisioning
                    ? "Getting a Let's Encrypt certificate…" : "Connecting…", null, false, null);
        }

        int done = 0;
        for (boolean ok : new boolean[] {notifOk, accessOk, listenerOk, batteryOk, live}) {
            if (ok) done++;
        }
        setText(setupCount, done == 5 ? "All set" : done + " of 5");
    }

    private void updateWebhookStatus(boolean paused) {
        String line;
        int color = TEXT_DIM;
        String last = BridgeService.webhookLast;
        if (webhookTesting) {
            line = "Sending test…";
        } else if (BridgeService.webhookUrl(this).isEmpty()) {
            line = "Off. Add a URL to push new notifications as they arrive.";
        } else if (last.isEmpty()) {
            line = paused ? "Paused. Notifications are not pushed until you resume."
                    : "On. Nothing has been sent yet.";
        } else {
            line = paused ? "Paused · " + last : last;
            color = BridgeService.webhookLastOk ? GREEN : AMBER;
        }
        setText(webhookStatus, line);
        webhookStatus.setTextColor(color);
        setEnabled(webhookTestButton, !webhookTesting);
    }

    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    // ---- Actions ----------------------------------------------------------

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } else {
            openNotificationSettings();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIFICATIONS || Build.VERSION.SDK_INT < 33) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        // Once Android stops showing the prompt, settings is the only way left to grant it.
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings();
        }
        updateUi();
    }

    private void openNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        open(i, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void requestBatteryExemption() {
        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    private void togglePause() {
        boolean pause = !BridgeService.isPaused(this);
        BridgeService.setPaused(this, pause);
        updateUi();
        Toast.makeText(this, pause ? "Paused. Remote access is off."
                : "Resumed. Connected clients can reach this phone again.", Toast.LENGTH_SHORT).show();
    }

    private void confirmRevokeAll() {
        new AlertDialog.Builder(this)
                .setTitle("Revoke all clients?")
                .setMessage("Every connected client loses access right away. "
                        + "To connect again, a client has to be approved with the pairing code.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Revoke All", (dialog, which) -> revokeAll())
                .show();
    }

    private void revokeAll() {
        setEnabled(revokeButton, false);
        new Thread(() -> {
            String message;
            try {
                int revoked = BridgeService.revokeAll();
                message = revoked == 1 ? "Revoked 1 client." : "Revoked " + revoked + " clients.";
            } catch (Exception e) {
                message = "Could not reach the server. Nothing was revoked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                BridgeService.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke").start();
    }

    private void saveHostname() {
        String host = hostInput.getText().toString().trim().toLowerCase(Locale.US)
                .replaceAll("[^a-z0-9-]", "").replaceAll("^-+|-+$", "");
        if (host.isEmpty()) {
            Toast.makeText(this, "Use letters, digits and hyphens.", Toast.LENGTH_SHORT).show();
            return;
        }
        hostInput.setText(host);
        hostInput.clearFocus();
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra(BridgeService.KEY_HOSTNAME, host);
        svc.putExtra(BridgeService.EXTRA_FORCE_RESTART, true);
        startForegroundService(svc);
        Toast.makeText(this, "Restarting as " + host, Toast.LENGTH_SHORT).show();
    }

    private void switchMode(String mode) {
        if (mode.equals(BridgeService.networkMode(this))) return;
        BridgeService.setNetworkMode(this, mode);
        updateUi();
        Toast.makeText(this, BridgeService.MODE_TAILNET.equals(mode)
                ? "Tailnet Only. Restarting; public access is off."
                : "Public Funnel. Restarting; the MCP URL is public again.", Toast.LENGTH_SHORT).show();
    }

    /** Stores what the webhook fields hold. Returns false, with a toast, when the URL cannot be used. */
    private boolean saveWebhook(boolean announce) {
        String url = webhookUrlInput.getText().toString().trim();
        String secret = webhookSecretInput.getText().toString().trim();
        String packages = webhookPackagesInput.getText().toString().trim();
        if (!url.isEmpty() && !BridgeService.looksLikeWebhookUrl(url)) {
            Toast.makeText(this, "Enter a full http:// or https:// URL.", Toast.LENGTH_SHORT).show();
            return false;
        }
        BridgeService.saveWebhook(this, url, secret, packages);
        webhookUrlInput.setText(url);
        webhookSecretInput.setText(secret);
        webhookPackagesInput.setText(BridgeService.webhookPackages(this));
        for (EditText e : new EditText[] {webhookUrlInput, webhookSecretInput, webhookPackagesInput}) {
            e.clearFocus();
        }
        if (announce) {
            Toast.makeText(this, url.isEmpty() ? "Webhook is off." : "Webhook saved.", Toast.LENGTH_SHORT).show();
        }
        updateUi();
        return true;
    }

    /** Saves the fields first, so the test always exercises what is on screen. */
    private void sendTestWebhook() {
        if (webhookTesting || !saveWebhook(false)) return;
        if (BridgeService.webhookUrl(this).isEmpty()) {
            Toast.makeText(this, "Add a webhook URL first.", Toast.LENGTH_SHORT).show();
            return;
        }
        webhookTesting = true;
        updateUi();
        new Thread(() -> {
            BridgeService.sendTestWebhook(this);
            runOnUiThread(() -> {
                webhookTesting = false;
                updateUi();
            });
        }, "droidpod-webhook-test").start();
    }

    private void copy(String what, String value, boolean sensitive) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || value == null || value.isEmpty()) return;
        ClipData clip = ClipData.newPlainText(what, value);
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        // Android 13+ shows its own confirmation.
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, what + " copied", Toast.LENGTH_SHORT).show();
        }
    }

    private void open(Intent intent, Intent fallback) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            if (fallback != null) {
                open(fallback, null);
            } else {
                Toast.makeText(this, "Could not open that screen on this device.", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Uri packageUri() {
        return Uri.parse("package:" + getPackageName());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String host = intent.getStringExtra(BridgeService.KEY_HOSTNAME);
        String key = intent.getStringExtra(BridgeService.KEY_AUTHKEY);
        if (host != null || key != null) {
            if (host != null && hostInput != null) hostInput.setText(host);
            BridgeService.start(this, host, key);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!BridgeService.serviceRunning) BridgeService.ensureStarted(this);
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    // ---- View helpers -----------------------------------------------------

    /** One checklist row: status icon, title, and an explanation plus action while it is not done. */
    private final class Step {
        final LinearLayout view;
        final TextView icon;
        final TextView desc;
        final Button action;
        private final TextView titleView;
        private Runnable onAction;
        private int shownState = -1;

        Step(String title) {
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.HORIZONTAL);

            icon = new TextView(MainActivity.this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(11);
            icon.setTypeface(Typeface.DEFAULT_BOLD);
            icon.setIncludeFontPadding(false);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(20), dp(20));
            ilp.rightMargin = dp(12);
            view.addView(icon, ilp);

            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            titleView = text(title, 14, TEXT, true);
            titleView.setMinHeight(dp(20));
            titleView.setGravity(Gravity.CENTER_VERTICAL);
            col.addView(titleView);
            desc = text("", 12, TEXT_DIM, false);
            desc.setLineSpacing(dp(2), 1f);
            col.addView(desc, topMargin(2));
            action = button("", false);
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            col.addView(action, topMargin(10, true));
            view.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        void setTitle(String title) {
            setText(titleView, title);
        }

        void set(int state, String description, String actionLabel, boolean primary, Runnable run) {
            if (state != shownState) {
                shownState = state;
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                if (state == DONE) {
                    bg.setColor(GREEN);
                    icon.setText("✓");
                    icon.setTextColor(BG);
                } else {
                    bg.setColor(Color.TRANSPARENT);
                    bg.setStroke(dp(2), state == TODO ? AMBER : 0xFF484F58);
                    icon.setText("");
                }
                icon.setBackground(bg);
            }

            boolean showDesc = state != DONE && description != null;
            desc.setVisibility(showDesc ? View.VISIBLE : View.GONE);
            if (showDesc) setText(desc, description);

            boolean showAction = state == TODO && actionLabel != null;
            action.setVisibility(showAction ? View.VISIBLE : View.GONE);
            if (showAction) {
                setText(action, actionLabel);
                styleButton(action, primary);
            }
            onAction = run;
        }
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(CARD);
        bg.setStroke(dp(1), STROKE);
        card.setBackground(bg);
        return card;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private TextView label(String value) {
        TextView t = text(value, 11, TEXT_DIM, true);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        Object current = b.getTag();
        if (current != null && (Boolean) current == primary) return;
        b.setTag(primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(primary ? PRIMARY : BUTTON);
        if (!primary) bg.setStroke(dp(1), BUTTON_STROKE);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(8));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, mask));
        b.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private LinearLayout buttonRow(Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.addView(first, wrap());
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(8);
        row.addView(second, lp);
        return row;
    }

    private void setBadge(String label, int color) {
        if (label.contentEquals(badge.getText())) return;
        badge.setText(label);
        badge.setTextColor(color);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(100));
        bg.setColor(withAlpha(color, 0x26));
        badge.setBackground(bg);
    }

    /** Skips the relayout a redundant setText causes on the one-second refresh. */
    private static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private static void setEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.4f);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dps) {
        return topMargin(dps, false);
    }

    private LinearLayout.LayoutParams topMargin(int dps, boolean wrapWidth) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                wrapWidth ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dps);
        return lp;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
