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
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {
    // Palette tokens shared with tsfunnel/authorize.go (Canon utility standard).
    private static final int BG = 0xFF141619;
    private static final int SURFACE = 0xFF1C2026;
    private static final int SURFACE_ALT = 0xFF1E2227;
    private static final int STROKE = 0xFF2A3038;
    private static final int BUTTON = 0xFF262C34;
    private static final int BUTTON_STROKE = 0xFF353D47;
    private static final int TEXT = 0xFFF1F3F5;
    private static final int TEXT_DIM = 0xFF9AA4B0;
    private static final int HINT = 0xFF8B96A3;

    private static final int GREEN = 0xFF3FB950;
    private static final int GREEN_TEXT = 0xFF56D364;
    private static final int GREEN_PRIMARY = 0xFF1F7A31;
    private static final int GREEN_SURFACE = 0xFF16281E;
    private static final int GREEN_STROKE = 0xFF274835;

    private static final int AMBER = 0xFFD29922;
    private static final int AMBER_TEXT = 0xFFF0B072;
    private static final int AMBER_SURFACE = 0xFF292014;
    private static final int AMBER_STROKE = 0xFF543D1D;

    private static final int BLUE = 0xFF6CB6FF;
    private static final int RED = 0xFFF87171;
    private static final int GRAY = 0xFF8B949E;

    private static final int DONE = 0;
    private static final int TODO = 1;
    private static final int WAITING = 2;

    private static final int TAB_HOME = 0;
    private static final int TAB_SETTINGS = 1;
    /** Caps content width on tablets and landscape screens so cards and labels stay balanced. */
    private static final int MAX_CONTENT_DP = 600;

    private static final int REQ_NOTIFICATIONS = 1001;
    /** Where MagicDNS and HTTPS certificates are switched on; also the fallback when control gave no Funnel link. */
    private static final String DNS_SETTINGS_URL = "https://login.tailscale.com/admin/dns";
    /** Where node key expiry can be disabled in the Tailscale admin console. */
    private static final String MACHINES_SETTINGS_URL = "https://login.tailscale.com/admin/machines";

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

    private int activeTab = TAB_HOME;
    private boolean checksExpanded = false;
    private int manualSetupStep = -1;
    private OnBackInvokedCallback backCallback;
    private boolean backCallbackRegistered = false;

    // Navigation & top-level containers
    private ScrollView scroll;
    private LinearLayout contentColumn;
    private int keyboardHeight;
    private TextView tabHomeBtn;
    private TextView tabSettingsBtn;
    private LinearLayout setupContainer;
    private LinearLayout homeContainer;
    private LinearLayout settingsContainer;

    // First-run Setup views
    private TextView setupProgressText;
    private View setupRestrictedBox;
    private SetupStep[] setupSteps;
    private TextView tailnetSwitchHint;

    // Home views
    private LinearLayout statusBanner;
    private View statusDot;
    private ProgressBar statusSpinner;
    private TextView statusTitle;
    private TextView statusDetail;
    private Button statusActionBtn;
    private LinearLayout warningBanner;
    private TextView warningText;
    private Button warningActionBtn;
    private TextView codeText;
    private TextView copyCodeLink;
    private TextView regenCodeLink;
    private LinearLayout pairingLockBox;
    private TextView pairingLockText;
    private TextView pairingUnlockLink;
    private TextView urlText;
    private TextView copyUrlLink;
    private TextView shareUrlLink;
    private TextView clientsText;
    private Button revokeButton;
    private LinearLayout clientsListBox;
    private String lastClientsSignature = "";
    private final Set<String> revokingClientIds = new HashSet<>();
    private Switch guardSwitch;
    private Switch overlaySwitch;

    // Settings views
    private TextView modeFunnelSeg;
    private TextView modeTailnetSeg;
    private EditText hostInput;
    /** The confirmation for settings that arrived by intent, while it is showing. */
    private AlertDialog pendingSetupDialog;
    private TextView webhookBadge;
    private EditText webhookUrlInput;
    private EditText webhookSecretInput;
    private EditText webhookPackagesInput;
    private Button webhookTestButton;
    private TextView webhookStatus;
    private boolean webhookTesting;
    private TextView checksSummaryText;
    private LinearLayout checksListBox;
    private View settingsRestrictedBox;
    private SetupStep[] settingsSteps;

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
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        root.addView(contentColumn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // targetSdk 35+ draws edge to edge. Pad the ScrollView for top/side bars
        // and extend bottom padding for gesture bar & IME keyboard.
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
            root.setPadding(dp(20), dp(16), dp(20), dp(32) + b);
            keyboardHeight = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom : (b > dp(160) ? b : 0);
            applyContentMaxWidth(root);
            revealFocusedField();
            return insets;
        });
        root.setPadding(dp(20), dp(16), dp(20), dp(32));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol)) applyContentMaxWidth(root);
        });

        contentColumn.addView(buildTopBar());

        setupContainer = buildSetupView();
        homeContainer = buildHomeView();
        settingsContainer = buildSettingsView();

        contentColumn.addView(setupContainer, topMargin(18));
        contentColumn.addView(homeContainer, topMargin(18));
        contentColumn.addView(settingsContainer, topMargin(18));

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> selectTab(TAB_HOME);
        }

        setContentView(scroll);
        handleIncomingIntent(getIntent());
        BridgeService.ensureStarted(this);
        updateUi();
    }

    @Override
    protected void onDestroy() {
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();
        super.onDestroy();
        syncBackCallback(false);
    }

    private void syncBackCallback(boolean intercept) {
        if (Build.VERSION.SDK_INT < 33 || backCallback == null) return;
        if (intercept && !backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            backCallbackRegistered = true;
        } else if (!intercept && backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallbackRegistered = false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (activeTab == TAB_SETTINGS) {
            selectTab(TAB_HOME);
            return;
        }
        super.onBackPressed();
    }

    // ---- Top bar ----------------------------------------------------------

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(48));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
        ilp.rightMargin = dp(10);
        bar.addView(icon, ilp);

        TextView title = text("DroidPod", 20, TEXT, true);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setCornerRadius(dp(10));
        segBg.setColor(SURFACE_ALT);
        segBg.setStroke(dp(1), STROKE);
        seg.setBackground(segBg);

        tabHomeBtn = segTab("Home");
        tabHomeBtn.setOnClickListener(v -> selectTab(TAB_HOME));
        tabSettingsBtn = segTab("Settings");
        tabSettingsBtn.setOnClickListener(v -> selectTab(TAB_SETTINGS));

        seg.addView(tabHomeBtn);
        LinearLayout.LayoutParams slp = wrap();
        slp.leftMargin = dp(2);
        seg.addView(tabSettingsBtn, slp);
        bar.addView(seg, wrap());
        return bar;
    }

    private TextView segTab(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(38));
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        return t;
    }

    private void selectTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        syncBackCallback(activeTab == TAB_SETTINGS);
        scroll.scrollTo(0, 0);
        updateUi();
    }

    // ---- First-Run Setup View --------------------------------------------

    private LinearLayout buildSetupView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text("Finish setup", 18, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setupProgressText = text("", 13, TEXT_DIM, true);
        header.addView(setupProgressText, wrap());
        container.addView(header);

        TextView intro = text("Complete these steps once to turn this phone into a standalone MCP server.",
                13, TEXT_DIM, false);
        intro.setLineSpacing(dp(2), 1f);
        container.addView(intro, topMargin(4));

        setupRestrictedBox = buildRestrictedHint();
        container.addView(setupRestrictedBox, topMargin(14));

        String[] titles = {
            "Allow notifications",
            "Enable Accessibility service",
            "Enable Notification access",
            "Disable battery optimization",
            "Connect Tailscale & Funnel"
        };
        setupSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            final int idx = i;
            setupSteps[i] = new SetupStep(i + 1, titles[i], () -> {
                manualSetupStep = (manualSetupStep == idx) ? -1 : idx;
                updateUi();
            });
            container.addView(setupSteps[i].view, topMargin(10));
        }

        tailnetSwitchHint = text("Want private tailnet-only access instead of Public Funnel? Switch mode in Settings →",
                12, BLUE, true);
        tailnetSwitchHint.setPadding(dp(16), dp(12), dp(16), dp(12));
        tailnetSwitchHint.setMinHeight(dp(48));
        tailnetSwitchHint.setGravity(Gravity.CENTER_VERTICAL);
        tailnetSwitchHint.setOnClickListener(v -> selectTab(TAB_SETTINGS));
        container.addView(tailnetSwitchHint, topMargin(6));

        return container;
    }

    private void applyContentMaxWidth(View parent) {
        int available = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
        if (available <= 0) {
            available = getResources().getDisplayMetrics().widthPixels - dp(40);
        }
        int target = Math.min(available, dp(MAX_CONTENT_DP));
        ViewGroup.LayoutParams lp = contentColumn.getLayoutParams();
        if (lp != null && lp.width != target) {
            lp.width = target;
            contentColumn.setLayoutParams(lp);
        }
    }

    // ---- Home View (Live / Paused Dashboard) -----------------------------

    private LinearLayout buildHomeView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Status Hero Banner
        statusBanner = new LinearLayout(this);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout statusCol = new LinearLayout(this);
        statusCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREEN_TEXT);
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        titleRow.addView(statusDot, dlp);

        statusSpinner = makeSpinner(GREEN_TEXT);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(dp(15), dp(15));
        splp.rightMargin = dp(8);
        statusSpinner.setVisibility(View.GONE);
        titleRow.addView(statusSpinner, splp);

        statusTitle = text("", 16, GREEN_TEXT, true);
        titleRow.addView(statusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusDetail = text("", 13, TEXT_DIM, false);
        statusDetail.setLineSpacing(dp(2), 1f);
        statusCol.addView(titleRow);
        statusCol.addView(statusDetail, topMargin(3));

        statusActionBtn = button("Pause", false);
        statusBanner.addView(statusCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams alp = wrap();
        alp.leftMargin = dp(12);
        statusBanner.addView(statusActionBtn, alp);
        container.addView(statusBanner);

        // 2) Inline Warning Banner (shown only if a permission/service drops after setup)
        warningBanner = new LinearLayout(this);
        warningBanner.setOrientation(LinearLayout.HORIZONTAL);
        warningBanner.setGravity(Gravity.CENTER_VERTICAL);
        warningBanner.setPadding(dp(16), dp(12), dp(14), dp(12));
        GradientDrawable wbg = new GradientDrawable();
        wbg.setCornerRadius(dp(12));
        wbg.setColor(AMBER_SURFACE);
        wbg.setStroke(dp(1), AMBER_STROKE);
        warningBanner.setBackground(wbg);

        warningText = text("", 13, AMBER_TEXT, true);
        warningText.setLineSpacing(dp(2), 1f);
        warningActionBtn = button("Fix", false);
        warningActionBtn.setOnClickListener(v -> {
            checksExpanded = true;
            selectTab(TAB_SETTINGS);
        });
        warningBanner.addView(warningText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams flp = wrap();
        flp.leftMargin = dp(10);
        warningBanner.addView(warningActionBtn, flp);
        container.addView(warningBanner, topMargin(12));

        // 3) Connect Card (Pairing Code + MCP URL)
        LinearLayout connectCard = card();

        LinearLayout codeHeader = new LinearLayout(this);
        codeHeader.setGravity(Gravity.CENTER_VERTICAL);
        codeHeader.addView(text("Pairing code", 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyCodeLink = inlineAction("Copy", BLUE, false);
        copyCodeLink.setOnClickListener(v -> copy("Pairing code", BridgeService.getPairingCode(this), true));
        regenCodeLink = inlineAction("New", BLUE, true);
        regenCodeLink.setOnClickListener(v -> {
            BridgeService.rotatePairingCode(this);
            updateUi();
            Toast.makeText(this, "New pairing code. Existing clients stay connected.", Toast.LENGTH_SHORT).show();
        });
        codeHeader.addView(copyCodeLink, wrap());
        codeHeader.addView(regenCodeLink, wrap());
        connectCard.addView(codeHeader);

        codeText = text("", 32, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.06f);
        // Keeps the code out of accessibility trees that skip unimportant views;
        // PhoneAccessibilityService.ownSafe also redacts it as a second layer.
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectCard.addView(codeText, topMargin(2));

        TextView codeHint = text("Enter this code on the browser consent page when connecting a new client.",
                12, TEXT_DIM, false);
        codeHint.setLineSpacing(dp(2), 1f);
        connectCard.addView(codeHint, topMargin(6));

        // Shown only while wrong codes have locked pairing. Anyone who can
        // reach the consent page can cause the lock; only this button lifts it.
        pairingLockBox = new LinearLayout(this);
        pairingLockBox.setGravity(Gravity.CENTER_VERTICAL);
        pairingLockText = text("", 12, AMBER_TEXT, true);
        pairingLockText.setLineSpacing(dp(2), 1f);
        pairingLockBox.addView(pairingLockText,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pairingUnlockLink = inlineAction("Unlock", BLUE, true);
        pairingUnlockLink.setOnClickListener(v -> unlockPairing());
        pairingLockBox.addView(pairingUnlockLink, wrap());
        pairingLockBox.setVisibility(View.GONE);
        connectCard.addView(pairingLockBox, topMargin(6));

        addDivider(connectCard, 16);

        LinearLayout urlHeader = new LinearLayout(this);
        urlHeader.setGravity(Gravity.CENTER_VERTICAL);
        urlHeader.addView(text("MCP URL", 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyUrlLink = inlineAction("Copy", BLUE, false);
        copyUrlLink.setOnClickListener(v -> copy("MCP URL", BridgeService.mcpUrl, false));
        shareUrlLink = inlineAction("Share", BLUE, true);
        shareUrlLink.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, BridgeService.mcpUrl);
            startActivity(Intent.createChooser(send, "Share MCP URL"));
        });
        urlHeader.addView(copyUrlLink, wrap());
        urlHeader.addView(shareUrlLink, wrap());
        connectCard.addView(urlHeader, topMargin(10));

        urlText = text("", 13, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1f);
        connectCard.addView(urlText, topMargin(2));

        container.addView(connectCard, topMargin(14));

        // 4) Access & Protection Card
        LinearLayout accessCard = card();
        accessCard.addView(text("Access & Protection", 16, TEXT, true));

        clientsText = text("", 13, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = dangerButton("Revoke All");
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        accessCard.addView(settingRow("Connected clients", clientsText, revokeButton), topMargin(14));

        clientsListBox = new LinearLayout(this);
        clientsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setCornerRadius(dp(10));
        clBg.setColor(BG);
        clBg.setStroke(dp(1), STROKE);
        clientsListBox.setBackground(clBg);
        clientsListBox.setVisibility(View.GONE);
        accessCard.addView(clientsListBox, topMargin(12));

        addDivider(accessCard, 14);

        TextView guardDesc = text("Blocks banking, 2FA authenticators, password managers, and wallets",
                12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        guardSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        guardSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guardSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guardSwitch.setMinHeight(dp(48));
        guardSwitch.setChecked(BridgeService.sensitiveGuardEnabled(this));
        guardSwitch.setOnCheckedChangeListener((v, on) -> {
            BridgeService.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? "Sensitive apps are protected."
                    : "Sensitive apps are no longer protected.", Toast.LENGTH_SHORT).show();
        });
        guardSwitch.setContentDescription("Protect sensitive apps");
        accessCard.addView(settingRow("Protect sensitive apps", guardDesc, guardSwitch), topMargin(14));

        addDivider(accessCard, 14);

        TextView overlayDesc = text("Shows a glowing screen border, a status label, and a cursor that glides to "
                        + "each tap and swipe while an agent is in control. Inputs wait up to 0.3 s for the cursor.",
                12, TEXT_DIM, false);
        overlayDesc.setLineSpacing(dp(2), 1f);
        overlaySwitch = new Switch(this);
        overlaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        overlaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        overlaySwitch.setMinHeight(dp(48));
        overlaySwitch.setChecked(BridgeService.showOverlayEnabled(this));
        overlaySwitch.setOnCheckedChangeListener((v, on) -> {
            BridgeService.setShowOverlay(this, on);
            Toast.makeText(this, on ? "Control indicator enabled."
                    : "Control indicator hidden.", Toast.LENGTH_SHORT).show();
        });
        overlaySwitch.setContentDescription("Control indicator");
        accessCard.addView(settingRow("Control indicator", overlayDesc, overlaySwitch), topMargin(14));

        container.addView(accessCard, topMargin(14));
        return container;
    }

    // ---- Settings View ---------------------------------------------------

    private LinearLayout buildSettingsView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Network & Hostname Card
        LinearLayout netCard = card();
        netCard.addView(text("Network", 16, TEXT, true));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable mbg = new GradientDrawable();
        mbg.setCornerRadius(dp(10));
        mbg.setColor(BG);
        mbg.setStroke(dp(1), STROKE);
        modeRow.setBackground(mbg);

        modeFunnelSeg = modeSegment("Public Funnel");
        modeFunnelSeg.setOnClickListener(v -> switchMode(BridgeService.MODE_FUNNEL));
        modeTailnetSeg = modeSegment("Tailnet Only");
        modeTailnetSeg.setOnClickListener(v -> switchMode(BridgeService.MODE_TAILNET));
        modeRow.addView(modeFunnelSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(4);
        modeRow.addView(modeTailnetSeg, mlp);
        netCard.addView(modeRow, topMargin(12));

        TextView modeHint = text("Public Funnel: for Claude, ChatGPT, Meta Muse · "
                + "Tailnet Only: private to your Tailscale devices", 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        netCard.addView(modeHint, topMargin(8));

        addDivider(netCard, 16);
        netCard.addView(text("Tailscale hostname", 13, TEXT_DIM, true), topMargin(14));

        SharedPreferences sp = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);
        hostInput = field(sp.getString(BridgeService.KEY_HOSTNAME, BridgeService.DEFAULT_HOSTNAME), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        Button saveHost = button("Save & Restart", false);
        saveHost.setOnClickListener(v -> saveHostname());

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setGravity(Gravity.CENTER_VERTICAL);
        hostRow.addView(hostInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams hlp = wrap();
        hlp.leftMargin = dp(8);
        hostRow.addView(saveHost, hlp);
        netCard.addView(hostRow, topMargin(8));
        container.addView(netCard);

        // 2) Notification Webhook Card
        LinearLayout hookCard = card();
        LinearLayout hookHeader = new LinearLayout(this);
        hookHeader.setGravity(Gravity.CENTER_VERTICAL);
        hookHeader.addView(text("Notification webhook", 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        webhookBadge = text("", 12, TEXT_DIM, true);
        hookHeader.addView(webhookBadge, wrap());
        hookCard.addView(hookHeader);

        TextView hookDesc = text("Pushes each new notification as JSON to a public or tailnet endpoint.",
                12, TEXT_DIM, false);
        hookDesc.setLineSpacing(dp(2), 1f);
        hookCard.addView(hookDesc, topMargin(4));

        hookCard.addView(text("Webhook URL", 13, TEXT_DIM, true), topMargin(14));
        // Visible-password keeps the URL readable here while PhoneAccessibilityService
        // treats it as a password field and never reads it back to remote clients.
        webhookUrlInput = field(BridgeService.webhookUrl(this), "https://example.com/hook",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookUrlInput, fieldParams());

        hookCard.addView(text("Signing secret (optional)", 13, TEXT_DIM, true), topMargin(12));
        webhookSecretInput = field(BridgeService.webhookSecret(this), "Signs each delivery with HMAC-SHA256",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        hookCard.addView(webhookSecretInput, fieldParams());

        hookCard.addView(text("Apps filter (optional)", 13, TEXT_DIM, true), topMargin(12));
        webhookPackagesInput = field(BridgeService.webhookPackages(this), "com.whatsapp, com.kakao.talk",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookPackagesInput, fieldParams());
        hookCard.addView(text("Leave blank to send every app allowed by Sensitive App Guard.", 12, TEXT_DIM, false),
                topMargin(6));

        Button saveHook = button("Save", false);
        saveHook.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button("Send Test", false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        hookCard.addView(buttonRow(saveHook, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        hookCard.addView(webhookStatus, topMargin(10));
        container.addView(hookCard, topMargin(14));

        // 3) System Checks Card (collapsible)
        LinearLayout checksCard = card();
        LinearLayout checksHeader = new LinearLayout(this);
        checksHeader.setGravity(Gravity.CENTER_VERTICAL);
        checksHeader.setMinimumHeight(dp(44));
        checksHeader.addView(text("System checks", 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        checksSummaryText = text("", 13, GREEN_TEXT, true);
        checksHeader.addView(checksSummaryText, wrap());
        checksHeader.setOnClickListener(v -> {
            checksExpanded = !checksExpanded;
            updateUi();
        });
        checksCard.addView(checksHeader);

        checksListBox = new LinearLayout(this);
        checksListBox.setOrientation(LinearLayout.VERTICAL);

        settingsRestrictedBox = buildRestrictedHint();
        checksListBox.addView(settingsRestrictedBox, topMargin(12));

        String[] titles = {
            "Notifications",
            "Accessibility service",
            "Notification access",
            "Battery optimization",
            "Tailscale & Funnel"
        };
        settingsSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            settingsSteps[i] = new SetupStep(i + 1, titles[i], null);
            checksListBox.addView(settingsSteps[i].view, topMargin(10));
        }
        checksCard.addView(checksListBox);
        container.addView(checksCard, topMargin(14));

        // 4) Version & security footer
        TextView footer = text("DroidPod v" + appVersionName() + " · OAuth 2.0 (PKCE S256) · Standalone tsnet",
                12, HINT, false);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(footer, topMargin(20));

        return container;
    }

    private View buildRestrictedHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(AMBER_SURFACE);
        bg.setStroke(dp(1), AMBER_STROKE);
        box.setBackground(bg);

        box.addView(text("Allow restricted settings first (Android 13+)", 14, AMBER_TEXT, true));
        TextView body = text("Android blocks Accessibility and Notification access for sideloaded apps. "
                + "Open App info → top-right ⋮ menu → Allow restricted settings. "
                + "If missing, try switching Accessibility on once and return.",
                12, TEXT, false);
        body.setLineSpacing(dp(2), 1f);
        box.addView(body, topMargin(4));
        Button open = button("Open App Info", false);
        open.setOnClickListener(v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null));
        box.addView(open, topMargin(10, true));
        return box;
    }

    // ---- State Sync -------------------------------------------------------

    private void updateUi() {
        String authUrl = BridgeService.authUrl;
        String setupError = BridgeService.setupError;
        boolean tailnetOnly = BridgeService.MODE_TAILNET.equals(BridgeService.networkMode(this));
        boolean live = BridgeService.funnelReady;
        boolean needsLogin = !live && !authUrl.isEmpty();
        boolean needsFunnel = !live && !needsLogin && !setupError.isEmpty();
        boolean paused = BridgeService.isPaused(this);

        boolean notifOk = notificationsAllowed();
        boolean accessOk = PhoneAccessibilityService.instance != null;
        boolean listenerOk = NotificationBridgeService.instance != null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        BridgeService.refreshPowerAndDataState(this);

        boolean[] flags = {notifOk, accessOk, listenerOk, batteryOk, live};
        int done = 0;
        int firstTodo = -1;
        for (int i = 0; i < flags.length; i++) {
            if (flags[i]) done++;
            else if (firstTodo < 0) firstTodo = i;
        }

        SharedPreferences sp = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);
        boolean setupCompletedOnce = sp.getBoolean(BridgeService.KEY_SETUP_COMPLETED, false);
        if (done == 5 && !setupCompletedOnce) {
            sp.edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).apply();
            setupCompletedOnce = true;
            manualSetupStep = -1;
        }
        // If already live on an upgraded install, treat setup as completed once.
        if (live && !setupCompletedOnce) {
            sp.edit().putBoolean(BridgeService.KEY_SETUP_COMPLETED, true).apply();
            setupCompletedOnce = true;
        }

        boolean showFirstRunSetup = activeTab == TAB_HOME && !setupCompletedOnce && done < 5;
        setupContainer.setVisibility(showFirstRunSetup ? View.VISIBLE : View.GONE);
        homeContainer.setVisibility(activeTab == TAB_HOME && !showFirstRunSetup ? View.VISIBLE : View.GONE);
        settingsContainer.setVisibility(activeTab == TAB_SETTINGS ? View.VISIBLE : View.GONE);

        styleSegTab(tabHomeBtn, activeTab == TAB_HOME);
        styleSegTab(tabSettingsBtn, activeTab == TAB_SETTINGS);

        // ---- Populate step data (used by both First-Run Setup and Settings System Checks)
        String tsTitle = tailnetOnly ? "Tailscale (Tailnet only)" : "Tailscale & Funnel";
        int tsState;
        String tsDesc;
        String tsAction;
        boolean tsPrimary;
        Runnable tsRun;
        String tsSubDone = null;
        String tsSubProgress = null;
        if (live) {
            tsState = DONE;
            tsDesc = null;
            tsAction = null;
            tsPrimary = false;
            tsRun = null;
        } else if (needsLogin) {
            tsState = TODO;
            tsDesc = "Sign in to add this device to your Tailscale tailnet.";
            tsAction = "Open Tailscale Login";
            tsPrimary = true;
            tsRun = () -> openTailscale(authUrl);
        } else if (needsFunnel && tailnetOnly) {
            tsState = TODO;
            tsDesc = "Enable MagicDNS and HTTPS certificates in the Tailscale admin console.";
            tsAction = "Open DNS Settings";
            tsPrimary = true;
            tsRun = () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(DNS_SETTINGS_URL)), null);
        } else if (needsFunnel) {
            String helpUrl = BridgeService.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            tsState = TODO;
            tsDesc = setupError.contains("HTTPS")
                    ? "HTTPS certificates are off. Enable HTTPS and Funnel in the Tailscale admin console."
                    : "Funnel is not enabled for this node yet. Allow it in the Tailscale admin console.";
            tsAction = "Open Funnel Settings";
            tsPrimary = true;
            tsRun = () -> openTailscale(target);
        } else {
            tsState = WAITING;
            tsDesc = null;
            tsAction = null;
            tsPrimary = false;
            tsRun = null;
            if (BridgeService.certProvisioning) {
                tsSubDone = "Tailscale connected";
                tsSubProgress = formatCertWait("Issuing HTTPS certificate via Let's Encrypt");
            } else if (!BridgeService.mcpUrl.isEmpty()) {
                tsSubDone = "Tailscale connected";
                tsSubProgress = tailnetOnly ? "Starting Tailnet-only HTTPS listener…" : "Opening Tailscale Funnel…";
            } else {
                tsSubProgress = "Connecting to Tailscale…";
            }
        }

        // First-Run Setup focus step
        int activeSetupIdx = (manualSetupStep >= 0 && manualSetupStep < 5 && !flags[manualSetupStep])
                ? manualSetupStep : firstTodo;
        setText(setupProgressText, done + " of 5 ready");
        boolean needRestricted = Build.VERSION.SDK_INT >= 33 && (!accessOk || !listenerOk);
        setupRestrictedBox.setVisibility(
                needRestricted && (activeSetupIdx == 1 || activeSetupIdx == 2) ? View.VISIBLE : View.GONE);

        bindStep(setupSteps[0], notifOk ? DONE : TODO, activeSetupIdx == 0,
                "Notifications",
                "Shows the persistent status notification that keeps the server alive.",
                "Allow Notifications", true, this::requestNotifications, null, null);
        bindStep(setupSteps[1], accessOk ? DONE : TODO, activeSetupIdx == 1,
                "Accessibility service",
                "Lets connected agents read the screen and perform taps. Turn on DroidPod Accessibility.",
                "Open Accessibility Settings", true,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(setupSteps[2], listenerOk ? DONE : TODO, activeSetupIdx == 2,
                "Notification access",
                "Lets agents read incoming notifications and send inline replies. Turn on DroidPod Notifications.",
                "Open Notification Access", true,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(setupSteps[3], batteryOk ? DONE : TODO, activeSetupIdx == 3,
                "Battery optimization",
                "Prevents Android from freezing the server while the device sits idle.",
                "Allow Background Use", true, this::requestBatteryExemption, null, null);
        bindStep(setupSteps[4], tsState, activeSetupIdx == 4,
                tsTitle, tsDesc, tsAction, tsPrimary, tsRun, tsSubDone, tsSubProgress);
        tailnetSwitchHint.setVisibility(!live && !tailnetOnly ? View.VISIBLE : View.GONE);

        // ---- Home Hero Banner
        int clients = BridgeService.clientCount;
        String names = BridgeService.clientNames;
        String modeLabel = tailnetOnly ? "Tailnet Only" : "Public Funnel";
        if (paused && !needsLogin && !needsFunnel) {
            styleBanner(AMBER_SURFACE, AMBER_STROKE);
            showStatusIndicator(false, AMBER_TEXT);
            statusTitle.setTextColor(AMBER_TEXT);
            setText(statusTitle, "Paused");
            setText(statusDetail, "Remote access and webhooks are off until you resume.");
            setText(statusActionBtn, "Resume");
            styleButton(statusActionBtn, true);
            statusActionBtn.setOnClickListener(v -> togglePause());
        } else if (live && !BridgeService.tsOnline) {
            styleBanner(AMBER_SURFACE, AMBER_STROKE);
            showStatusIndicator(true, AMBER_TEXT);
            statusTitle.setTextColor(AMBER_TEXT);
            setText(statusTitle, "Reconnecting…");
            setText(statusDetail, "Tailscale connection interrupted. Reconnecting automatically.");
            setText(statusActionBtn, "Pause");
            styleButton(statusActionBtn, false);
            statusActionBtn.setOnClickListener(v -> togglePause());
        } else if (live) {
            styleBanner(GREEN_SURFACE, GREEN_STROKE);
            showStatusIndicator(false, GREEN_TEXT);
            statusTitle.setTextColor(GREEN_TEXT);
            setText(statusTitle, "Live · " + modeLabel);
            String clientSummary = clients < 0 ? "Checking clients…"
                    : (clients == 0 ? "No clients paired yet" : clients + (clients == 1 ? " client" : " clients"));
            setText(statusDetail, clientSummary + " · TLS active");
            setText(statusActionBtn, "Pause");
            styleButton(statusActionBtn, false);
            statusActionBtn.setOnClickListener(v -> togglePause());
        } else if (needsLogin) {
            styleBanner(AMBER_SURFACE, AMBER_STROKE);
            showStatusIndicator(false, AMBER_TEXT);
            statusTitle.setTextColor(AMBER_TEXT);
            setText(statusTitle, BridgeService.tsKeyExpired ? "Tailscale key expired" : "Tailscale login required");
            setText(statusDetail, BridgeService.tsKeyExpired
                    ? "Sign in again and disable key expiry in the Tailscale admin console."
                    : "Sign in to connect this device to your tailnet.");
            setText(statusActionBtn, "Sign In");
            styleButton(statusActionBtn, true);
            statusActionBtn.setOnClickListener(v -> openTailscale(authUrl));
        } else if (needsFunnel) {
            String helpUrl = BridgeService.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            styleBanner(AMBER_SURFACE, AMBER_STROKE);
            showStatusIndicator(false, AMBER_TEXT);
            statusTitle.setTextColor(AMBER_TEXT);
            setText(statusTitle, tailnetOnly ? "HTTPS setup required" : "Funnel setup required");
            setText(statusDetail, BridgeService.lastStatus);
            setText(statusActionBtn, "Configure");
            styleButton(statusActionBtn, true);
            statusActionBtn.setOnClickListener(v -> openTailscale(target));
        } else if (BridgeService.certProvisioning) {
            styleBanner(SURFACE, STROKE);
            showStatusIndicator(true, GREEN_TEXT);
            statusTitle.setTextColor(TEXT);
            setText(statusTitle, "Issuing HTTPS certificate…");
            setText(statusDetail, "Tailscale connected · " + formatCertWait("Let's Encrypt"));
            setText(statusActionBtn, paused ? "Resume" : "Pause");
            styleButton(statusActionBtn, paused);
            statusActionBtn.setOnClickListener(v -> togglePause());
        } else {
            styleBanner(SURFACE, STROKE);
            showStatusIndicator(true, TEXT_DIM);
            statusTitle.setTextColor(TEXT);
            setText(statusTitle, !BridgeService.mcpUrl.isEmpty() ? "Starting listener…" : "Connecting to Tailscale…");
            setText(statusDetail, BridgeService.lastStatus);
            setText(statusActionBtn, paused ? "Resume" : "Pause");
            styleButton(statusActionBtn, paused);
            statusActionBtn.setOnClickListener(v -> togglePause());
        }

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        int missingLocal = (notifOk ? 0 : 1) + (accessOk ? 0 : 1) + (listenerOk ? 0 : 1) + (batteryOk ? 0 : 1);
        if (missingLocal > 0) {
            warningBanner.setVisibility(View.VISIBLE);
            String missingLabel = !accessOk ? "Accessibility service is off."
                    : !listenerOk ? "Notification access is off."
                    : !notifOk ? "Notifications are disabled."
                    : "Battery optimization is restricting background use.";
            setText(warningText, missingLabel);
            setText(warningActionBtn, "Fix");
            warningActionBtn.setOnClickListener(v -> {
                checksExpanded = true;
                selectTab(TAB_SETTINGS);
            });
        } else if (!BridgeService.tsKeyExpired && BridgeService.tsKeyExpiringSoon && BridgeService.tsKeyExpiryAt > 0L) {
            int days = BridgeService.daysUntilKeyExpiry();
            warningBanner.setVisibility(View.VISIBLE);
            setText(warningText, (days <= 1 ? "Tailscale key expires within 24 hours." : "Tailscale key expires in " + days + " days.")
                    + " Disable key expiry in the admin console.");
            setText(warningActionBtn, "Console");
            warningActionBtn.setOnClickListener(v ->
                    open(new Intent(Intent.ACTION_VIEW, Uri.parse(MACHINES_SETTINGS_URL)), null));
        } else if (!BridgeService.recentBackgroundKillNotice.isEmpty()) {
            warningBanner.setVisibility(View.VISIBLE);
            setText(warningText, BridgeService.recentBackgroundKillNotice);
            setText(warningActionBtn, "Dismiss");
            warningActionBtn.setOnClickListener(v -> {
                BridgeService.dismissBackgroundKillNotice(this);
                updateUi();
            });
        } else {
            warningBanner.setVisibility(View.GONE);
        }

        // Home Connect & Access cards
        String code = BridgeService.getPairingCode(this);
        setText(codeText, code.substring(0, 3) + " " + code.substring(3));
        long lockMs = BridgeService.pairingLockRemainingMs();
        if (lockMs > 0) {
            long minutes = (lockMs + 59_999L) / 60_000L;
            String left = lockMs < 60_000L ? "less than a minute" : minutes == 1 ? "1 minute" : minutes + " minutes";
            setText(pairingLockText, "Pairing is locked for " + left
                    + " after wrong codes. If that was not you, someone else is guessing.");
            pairingLockBox.setVisibility(View.VISIBLE);
        } else {
            pairingLockBox.setVisibility(View.GONE);
        }

        String url = BridgeService.mcpUrl;
        boolean hasUrl = !url.isEmpty();
        setText(urlText, hasUrl ? url : "Appears once Tailscale is connected");
        urlText.setTextColor(hasUrl ? TEXT : TEXT_DIM);
        setEnabled(copyUrlLink, hasUrl);
        setEnabled(shareUrlLink, hasUrl);

        List<BridgeService.ConnectedClient> clientList = BridgeService.connectedClients;
        if (clients < 0) {
            setText(clientsText, "Checking…");
        } else if (clients == 0) {
            setText(clientsText, "None paired yet");
        } else if (!clientList.isEmpty()) {
            setText(clientsText, clients + " connected");
        } else {
            setText(clientsText, clients + " connected" + (names.isEmpty() ? "" : " · " + names));
        }
        setEnabled(revokeButton, clients > 0);
        renderClientsList(clientList);
        if (guardSwitch.isChecked() != BridgeService.sensitiveGuardEnabled(this)) {
            guardSwitch.setChecked(BridgeService.sensitiveGuardEnabled(this));
        }
        if (overlaySwitch.isChecked() != BridgeService.showOverlayEnabled(this)) {
            overlaySwitch.setChecked(BridgeService.showOverlayEnabled(this));
        }

        // ---- Settings views
        styleModeSegment(modeFunnelSeg, !tailnetOnly);
        styleModeSegment(modeTailnetSeg, tailnetOnly);
        updateWebhookStatus(paused);

        boolean showChecks = checksExpanded || done < 5;
        checksListBox.setVisibility(showChecks ? View.VISIBLE : View.GONE);
        setText(checksSummaryText, (done == 5 ? "5/5 ready" : done + "/5 ready") + (showChecks ? " · Hide" : " · Show"));
        checksSummaryText.setTextColor(done == 5 ? GREEN_TEXT : AMBER_TEXT);
        settingsRestrictedBox.setVisibility(needRestricted ? View.VISIBLE : View.GONE);

        bindStep(settingsSteps[0], notifOk ? DONE : TODO, !notifOk,
                "Notifications", "Keeps the server status notification visible.",
                "Allow", false, this::requestNotifications, null, null);
        bindStep(settingsSteps[1], accessOk ? DONE : TODO, !accessOk,
                "Accessibility service", "Turn on DroidPod Accessibility to read and operate the screen.",
                "Open Settings", false,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(settingsSteps[2], listenerOk ? DONE : TODO, !listenerOk,
                "Notification access", "Turn on DroidPod Notifications to read and reply to notifications.",
                "Open Settings", false,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(settingsSteps[3], batteryOk ? DONE : TODO, !batteryOk,
                "Battery optimization", "Allow unrestricted background operation.",
                "Allow", false, this::requestBatteryExemption, null, null);
        bindStep(settingsSteps[4], tsState, !live, tsTitle, tsDesc, tsAction, tsPrimary, tsRun, tsSubDone, tsSubProgress);
    }

    private void bindStep(SetupStep step, int state, boolean expanded, String title,
                          String desc, String actionLabel, boolean primary, Runnable run,
                          String subDone, String subProgress) {
        step.setTitle(title);
        step.set(state, expanded, desc, actionLabel, primary, run, subDone, subProgress);
    }

    private String formatCertWait(String prefix) {
        long since = BridgeService.certProvisioningSince;
        long sec = since > 0L ? Math.max(0L, (SystemClock.elapsedRealtime() - since) / 1000L) : 0L;
        if (sec >= 60L) {
            return prefix + " (still working · " + sec + "s)";
        }
        return sec > 0L
                ? prefix + " (usually 20–45s · " + sec + "s)"
                : prefix + " (usually 20–45s)…";
    }

    private void updateWebhookStatus(boolean paused) {
        String line;
        int color = TEXT_DIM;
        String last = BridgeService.webhookLast;
        boolean configured = !BridgeService.webhookUrl(this).isEmpty();
        setText(webhookBadge, !configured ? "Off" : (paused ? "Paused" : "On"));
        webhookBadge.setTextColor(!configured ? TEXT_DIM : (paused ? AMBER_TEXT : GREEN_TEXT));

        if (webhookTesting) {
            line = "Sending test…";
        } else if (!configured) {
            line = "Off. Add a URL to push new notifications as they arrive.";
        } else if (last.isEmpty()) {
            line = paused ? "Paused. Notifications are not pushed until you resume."
                    : "Active. No notifications sent yet.";
        } else {
            line = paused ? "Paused · " + last : last;
            color = BridgeService.webhookLastOk ? GREEN_TEXT : AMBER_TEXT;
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

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return TextUtils.isEmpty(v) ? "0.5.0" : v;
        } catch (Exception e) {
            return "0.5.0";
        }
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

    private void renderClientsList(List<BridgeService.ConnectedClient> clients) {
        if (clients == null || clients.isEmpty()) {
            clientsListBox.setVisibility(View.GONE);
            if (!lastClientsSignature.isEmpty()) {
                clientsListBox.removeAllViews();
                lastClientsSignature = "";
            }
            return;
        }
        clientsListBox.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeService.ConnectedClient c : clients) {
            sig.append(c.clientId).append('|').append(c.clientName).append('|').append(c.createdAt)
                    .append('|').append(revokingClientIds.contains(c.clientId) ? '1' : '0').append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastClientsSignature)) return;
        lastClientsSignature = nextSig;

        clientsListBox.removeAllViews();
        for (int i = 0; i < clients.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                clientsListBox.addView(sep, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            BridgeService.ConnectedClient c = clients.get(i);
            clientsListBox.addView(buildClientRow(c));
        }
    }

    private View buildClientRow(BridgeService.ConnectedClient c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(10), dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView nameView = text(c.clientName, 14, TEXT, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nameView);

        String sub = formatClientMeta(c);
        TextView metaView = text(sub, 12, TEXT_DIM, false);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(metaView, topMargin(2));

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean revoking = revokingClientIds.contains(c.clientId);
        TextView revokeLink = inlineAction(revoking ? "Revoking…" : "Revoke", RED, true);
        setEnabled(revokeLink, !revoking);
        revokeLink.setContentDescription("Revoke " + c.clientName);
        revokeLink.setOnClickListener(v -> confirmRevokeClient(c));
        LinearLayout.LayoutParams rlp = wrap();
        rlp.leftMargin = dp(8);
        row.addView(revokeLink, rlp);
        return row;
    }

    private static String formatClientMeta(BridgeService.ConnectedClient c) {
        String id = shortClientId(c.clientId);
        if (c.createdAt <= 0L) return id;
        String date = new SimpleDateFormat("MMM d, HH:mm", Locale.US).format(new Date(c.createdAt * 1000L));
        return "Paired " + date + " · " + id;
    }

    private static String shortClientId(String id) {
        if (id == null) return "";
        return id.length() > 14 ? id.substring(0, 14) + "…" : id;
    }

    private void confirmRevokeClient(BridgeService.ConnectedClient c) {
        new AlertDialog.Builder(this)
                .setTitle("Revoke " + c.clientName + "?")
                .setMessage("This client loses access right away. "
                        + "To connect again, it has to be approved with the pairing code.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Revoke", (dialog, which) -> revokeClient(c))
                .show();
    }

    private void revokeClient(BridgeService.ConnectedClient c) {
        if (!revokingClientIds.add(c.clientId)) return;
        updateUi();
        new Thread(() -> {
            String message;
            try {
                boolean revoked = BridgeService.revokeClient(c.clientId);
                message = revoked ? "Revoked " + c.clientName + "."
                        : c.clientName + " was already revoked.";
            } catch (Exception e) {
                message = "Could not reach the server. Nothing was revoked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                revokingClientIds.remove(c.clientId);
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                BridgeService.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke-one").start();
    }

    private void unlockPairing() {
        setEnabled(pairingUnlockLink, false);
        new Thread(() -> {
            String message;
            try {
                BridgeService.unlockPairing();
                message = "Pairing unlocked. Enter the code again on the consent page.";
            } catch (Exception e) {
                message = "Could not reach the server. Pairing is still locked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                setEnabled(pairingUnlockLink, true);
                BridgeService.pollControl(this);
                updateUi();
            });
        }, "droidpod-pairing-unlock").start();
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
        String host = SetupExtras.cleanHostname(hostInput.getText().toString());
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
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, what + " copied", Toast.LENGTH_SHORT).show();
        }
    }

    /** Opens a sign-in or help link, and only one that is on tailscale.com over https. */
    private void openTailscale(String url) {
        if (!SafeUrls.isTailscale(url)) {
            Toast.makeText(this, "That link is not a Tailscale link, so it was not opened.", Toast.LENGTH_SHORT).show();
            return;
        }
        open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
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

    /**
     * Tailscale settings can arrive as extras on the intent that opens the
     * app, which is how adb provisions a device. This is the launcher
     * activity, so any other app on the phone can send the same intent: the
     * settings are only offered here, and applied when the user confirms.
     */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String rawHost = intent.getStringExtra(BridgeService.KEY_HOSTNAME);
        String rawKey = intent.getStringExtra(BridgeService.KEY_AUTHKEY);
        if (rawHost == null && rawKey == null) return;
        // Offer them once: not again when the activity is rebuilt.
        intent.removeExtra(BridgeService.KEY_HOSTNAME);
        intent.removeExtra(BridgeService.KEY_AUTHKEY);

        String host = SetupExtras.cleanHostname(rawHost);
        String key = rawKey == null ? "" : rawKey.trim();
        if (!key.isEmpty() && !SetupExtras.isAuthKey(key)) {
            Toast.makeText(this, "Ignored setup data that is not a Tailscale auth key.", Toast.LENGTH_LONG).show();
            key = "";
        }
        SharedPreferences sp = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);
        boolean newHost = !host.isEmpty()
                && !host.equals(sp.getString(BridgeService.KEY_HOSTNAME, BridgeService.DEFAULT_HOSTNAME));
        if (!newHost && key.isEmpty()) return;
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();

        StringBuilder message = new StringBuilder("Something outside the app (adb, or another app on this phone) asked to change DroidPod's Tailscale settings:\n");
        if (newHost) message.append("\n• Hostname: ").append(host);
        if (!key.isEmpty()) {
            message.append("\n• A Tailscale auth key. This phone will join the tailnet the key belongs to.");
        }
        message.append("\n\nApply only if you started this yourself. The server restarts.");
        final String applyHost = newHost ? host : null;
        final String applyKey = key.isEmpty() ? null : key;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Apply Tailscale settings?")
                .setMessage(message.toString())
                .setCancelable(false)
                .setNegativeButton("Ignore", null)
                .setPositiveButton("Apply", (d, which) -> {
                    if (applyHost != null && hostInput != null) hostInput.setText(applyHost);
                    BridgeService.start(this, applyHost, applyKey);
                })
                .create();
        dialog.setOnDismissListener(d -> {
            if (pendingSetupDialog == d) pendingSetupDialog = null;
        });
        dialog.show();
        // A window drawn over the dialog must not be able to pass a tap on to it.
        if (dialog.getWindow() != null) dialog.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        for (int which : new int[] {AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = dialog.getButton(which);
            if (b != null) b.setFilterTouchesWhenObscured(true);
        }
        pendingSetupDialog = dialog;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!BridgeService.serviceRunning) BridgeService.ensureStarted(this);
        BridgeService.refreshPowerAndDataState(this);
        BridgeService.refreshAlertNotification(this);
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    // ---- View helpers -----------------------------------------------------

    /** Progressive setup row: aligned vertical rail across completed rows and active card. */
    private final class SetupStep {
        final LinearLayout view;
        final TextView icon;
        final TextView titleView;
        final TextView desc;
        final LinearLayout progressBox;
        final LinearLayout subDoneRow;
        final TextView subDoneText;
        final LinearLayout subWaitRow;
        final TextView subWaitText;
        final Button action;
        private Runnable onAction;
        private int shownState = -1;
        private boolean shownExpanded = false;

        SetupStep(int index, String title, Runnable onHeaderTap) {
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(36));

            icon = new TextView(MainActivity.this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(11);
            icon.setTypeface(Typeface.DEFAULT_BOLD);
            icon.setIncludeFontPadding(false);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ilp.rightMargin = dp(12);
            header.addView(icon, ilp);

            titleView = text(index + ". " + title, 14, TEXT, true);
            header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            view.addView(header);

            desc = text("", 13, TEXT_DIM, false);
            desc.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams dlp = topMargin(8);
            dlp.leftMargin = dp(34);
            view.addView(desc, dlp);

            // Multi-stage progress block (used while connecting / issuing ACME TLS certificate).
            progressBox = new LinearLayout(MainActivity.this);
            progressBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams plp = topMargin(10);
            plp.leftMargin = dp(34);
            view.addView(progressBox, plp);

            subDoneRow = new LinearLayout(MainActivity.this);
            subDoneRow.setOrientation(LinearLayout.HORIZONTAL);
            subDoneRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView check = new TextView(MainActivity.this);
            check.setText("✓");
            check.setTextSize(12);
            check.setTextColor(GREEN_TEXT);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams clp = wrap();
            clp.rightMargin = dp(8);
            subDoneRow.addView(check, clp);
            subDoneText = text("", 13, TEXT, true);
            subDoneRow.addView(subDoneText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subDoneRow);

            subWaitRow = new LinearLayout(MainActivity.this);
            subWaitRow.setOrientation(LinearLayout.HORIZONTAL);
            subWaitRow.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spin = makeSpinner(GREEN_TEXT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(15), dp(15));
            slp.rightMargin = dp(8);
            subWaitRow.addView(spin, slp);
            subWaitText = text("", 13, TEXT_DIM, false);
            subWaitText.setLineSpacing(dp(2), 1f);
            subWaitRow.addView(subWaitText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subWaitRow, topMargin(6));

            action = button("", true);
            action.setMinWidth(dp(180));
            action.setMinimumWidth(dp(180));
            action.setPadding(dp(20), 0, dp(20), 0);
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            LinearLayout.LayoutParams alp = topMargin(12, true);
            alp.leftMargin = dp(34);
            view.addView(action, alp);

            if (onHeaderTap != null) {
                header.setOnClickListener(v -> onHeaderTap.run());
            }
        }

        void setTitle(String title) {
            setText(titleView, title);
        }

        void set(int state, boolean expanded, String description, String actionLabel, boolean primary,
                 Runnable run, String subDone, String subProgress) {
            boolean showDetail = expanded && state != DONE;
            if (state != shownState || showDetail != shownExpanded) {
                shownState = state;
                shownExpanded = showDetail;

                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setCornerRadius(dp(12));
                if (showDetail) {
                    cardBg.setColor(SURFACE);
                    cardBg.setStroke(dp(1), state == TODO ? BUTTON_STROKE : STROKE);
                    view.setPadding(dp(16), dp(14), dp(16), dp(16));
                } else {
                    cardBg.setColor(Color.TRANSPARENT);
                    // Keep the exact same horizontal inset as active cards so all 5 icons share one vertical axis.
                    view.setPadding(dp(16), dp(6), dp(16), dp(6));
                }
                view.setBackground(cardBg);

                GradientDrawable ibg = new GradientDrawable();
                ibg.setShape(GradientDrawable.OVAL);
                if (state == DONE) {
                    ibg.setColor(GREEN_PRIMARY);
                    icon.setText("✓");
                    icon.setTextColor(Color.WHITE);
                    titleView.setTextColor(TEXT_DIM);
                } else if (showDetail) {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(2), state == TODO ? GREEN : GREEN_TEXT);
                    icon.setText("");
                    titleView.setTextColor(TEXT);
                } else {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(1.5f), 0xFF484F58);
                    icon.setText("");
                    titleView.setTextColor(TEXT_DIM);
                }
                icon.setBackground(ibg);
            }

            boolean showDesc = showDetail && description != null;
            desc.setVisibility(showDesc ? View.VISIBLE : View.GONE);
            if (showDesc) setText(desc, description);

            boolean showProgress = showDetail && (subDone != null || subProgress != null);
            progressBox.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                boolean hasDone = subDone != null;
                subDoneRow.setVisibility(hasDone ? View.VISIBLE : View.GONE);
                if (hasDone) setText(subDoneText, subDone);
                boolean hasWait = subProgress != null;
                subWaitRow.setVisibility(hasWait ? View.VISIBLE : View.GONE);
                if (hasWait) {
                    setText(subWaitText, subProgress);
                    ((LinearLayout.LayoutParams) subWaitRow.getLayoutParams()).topMargin = hasDone ? dp(6) : 0;
                }
            }

            boolean showAction = showDetail && state == TODO && actionLabel != null;
            action.setVisibility(showAction ? View.VISIBLE : View.GONE);
            if (showAction) {
                setText(action, actionLabel);
                styleButton(action, primary);
            }
            onAction = run;
        }
    }

    private ProgressBar makeSpinner(int tintColor) {
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        pb.setIndeterminate(true);
        pb.setIndeterminateTintList(ColorStateList.valueOf(tintColor));
        return pb;
    }

    private void styleBanner(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(fill);
        bg.setStroke(dp(1), stroke);
        statusBanner.setBackground(bg);
    }

    private void showStatusIndicator(boolean spinning, int color) {
        statusSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(spinning ? View.GONE : View.VISIBLE);
        if (spinning) {
            statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(color));
        } else {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(color);
            statusDot.setBackground(bg);
        }
    }

    private void styleSegTab(TextView tab, boolean active) {
        Object cur = tab.getTag();
        if (cur != null && (Boolean) cur == active) return;
        tab.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? 0xFF2D333B : Color.TRANSPARENT);
        tab.setBackground(bg);
        tab.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView modeSegment(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(44));
        t.setPadding(dp(10), dp(10), dp(10), dp(10));
        return t;
    }

    private void styleModeSegment(TextView seg, boolean active) {
        Object cur = seg.getTag();
        if (cur != null && (Boolean) cur == active) return;
        seg.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? GREEN_PRIMARY : Color.TRANSPARENT);
        seg.setBackground(bg);
        seg.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView inlineAction(String label, int color, boolean trailing) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMinHeight(dp(44));
        t.setGravity(Gravity.CENTER);
        // Align the trailing inline link flush with the card's right edge (matching Pause / Revoke All / Switch).
        t.setPadding(dp(10), dp(8), trailing ? dp(2) : dp(10), dp(8));
        return t;
    }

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

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(SURFACE);
        bg.setStroke(dp(1), STROKE);
        card.setBackground(bg);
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
        e.setTypeface(Typeface.MONOSPACE);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(48));
        e.setMinimumHeight(dp(48));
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

    private void revealFocusedField() {
        if (keyboardHeight <= 0) return;
        scroll.post(() -> {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText) || keyboardHeight <= 0) return;
            Rect r = new Rect(0, 0, focused.getWidth(), focused.getHeight());
            scroll.offsetDescendantRectToMyCoords(focused, r);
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        return lp;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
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
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    private Button dangerButton(String label) {
        Button b = button(label, false);
        b.setTextColor(RED);
        b.setTag(null);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        Object current = b.getTag();
        if (current != null && (Boolean) current == primary) return;
        b.setTag(primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(primary ? GREEN_PRIMARY : BUTTON);
        if (!primary) bg.setStroke(dp(1), BUTTON_STROKE);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(9));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, mask));
        b.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private LinearLayout buttonRow(Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.addView(first, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(second, lp);
        return row;
    }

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
