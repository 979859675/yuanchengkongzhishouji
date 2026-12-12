package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

/**
 * The screen as a client reads it: which views become lines of the tree, what
 * each line says, what is left out, and when a node id stops being good.
 */
@RunWith(RobolectricTestRunner.class)
public class ScreenTreeTest {
    private static final String SETTINGS = "com.android.settings";
    private static final String CHAT = "com.example.chat";
    private static final String VAULT = "com.x8bit.bitwarden";
    private static final String SYSTEM_UI = "com.android.systemui";

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
    }

    private static Node view(String pkg, String cls, int l, int t, int r, int b) {
        return Node.of(pkg, "android.widget." + cls, l, t, r, b);
    }

    private static Node settingsScreen() {
        String p = SETTINGS;
        Node list = view(p, "RecyclerView", 0, 64, 320, 470).scroll().id(p + ":id/list");
        list.add(
                view(p, "LinearLayout", 0, 64, 320, 112).click().add(
                        view(p, "TextView", 16, 70, 200, 90).text("Wi-Fi").id("android:id/title"),
                        view(p, "TextView", 16, 90, 200, 108).text("Connected to Home").id("android:id/summary")),
                view(p, "LinearLayout", 0, 112, 320, 160).click().add(
                        view(p, "TextView", 16, 118, 200, 138).text("Bluetooth"),
                        view(p, "TextView", 16, 138, 200, 156).text("Off"),
                        view(p, "Switch", 260, 120, 310, 152).click().check(false).desc("Bluetooth")),
                view(p, "LinearLayout", 0, 160, 320, 208).click().longClick().text("Display").add(
                        view(p, "TextView", 16, 166, 200, 186).text("display"),
                        view(p, "TextView", 16, 186, 200, 204).text("Dark theme"),
                        view(p, "TextView", 210, 186, 300, 204).text("Dark theme")),
                view(p, "LinearLayout", 0, 208, 320, 256).click().disable().add(
                        view(p, "ImageView", 16, 216, 48, 248).desc("Battery icon"),
                        view(p, "TextView", 56, 214, 200, 234).text("Battery")),
                view(p, "LinearLayout", 0, 256, 320, 304).click().add(
                        view(p, "TextView", 0, 256, 40, 270).text("one"),
                        view(p, "TextView", 40, 256, 80, 270).text("two"),
                        view(p, "TextView", 80, 256, 120, 270).text("three"),
                        view(p, "TextView", 120, 256, 160, 270).text("four"),
                        view(p, "TextView", 160, 256, 200, 270).text("five"),
                        view(p, "TextView", 200, 256, 240, 270).text("six"),
                        view(p, "TextView", 240, 256, 280, 270).text("seven")),
                view(p, "FrameLayout", 0, 304, 320, 352).click().add(
                        view(p, "Button", 16, 310, 120, 346).click().text("Advanced")),
                view(p, "FrameLayout", 0, 352, 320, 400).click().id(p + ":id/footer").add(
                        view(p, "Button", 16, 358, 120, 394).click().text("Reset")),
                view(p, "View", 0, 400, 320, 404).click().desc("peeking out from under the bar"),
                view(p, "TextView", 16, 410, 200, 430).text("About phone").select(),
                view(p, "TextView", 16, 430, 200, 450).text("Not on screen").invisible(),
                view(p, "View", 16, 450, 200, 466));
        return view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "TextView", 16, 24, 200, 56).text("  Settings ").id(p + ":id/action_bar_title"),
                view(p, "ImageButton", 272, 24, 304, 56).click().desc("Search settings"),
                list);
    }

    @Test
    public void rowsAndLabels() throws Exception {
        Transcript log = new Transcript();
        A11y a = new A11y();
        a.app("Settings", settingsScreen());
        log.title("a settings screen, as a client asks for it by default");
        log.text(a.capture("{}"));
        log.title("the same with every view that has a size");
        log.text(a.capture("{\"only_interactive\":false}"));
        log.title("the same as JSON");
        log.text(a.capture("{\"format\":\"json\"}"));
        log.title("any other format is the compact one");
        log.text(a.captureSummary("{\"format\":\"xml\"}"));
        Golden.check("tree-rows", log.text());
    }

    @Test
    public void fields() throws Exception {
        String p = CHAT;
        String longText = "0123456789".repeat(31);
        Node root = view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "EditText", 0, 0, 320, 40).edit().click().text("Search").hint("Search").showingHint(),
                view(p, "EditText", 0, 40, 320, 80).edit().text("Name").hint("Name"),
                view(p, "EditText", 0, 80, 320, 120).edit().text("Alice").hint("Name").focus(),
                view(p, "EditText", 0, 120, 320, 160).edit().hint("Email"),
                view(p, "EditText", 0, 160, 320, 200).edit().text("Shown as a hint, no hint text set").showingHint(),
                view(p, "TextView", 0, 200, 320, 220).text("Label").hint("Label"),
                view(p, "EditText", 0, 220, 320, 240).edit().password().text("hunter2").id(p + ":id/password"),
                view(p, "EditText", 0, 240, 320, 260).edit().password().hint("Password"),
                view(p, "EditText", 0, 260, 320, 280).edit().text("hunter2")
                        .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD),
                view(p, "EditText", 0, 280, 320, 300).edit().text("hunter2")
                        .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD),
                view(p, "EditText", 0, 300, 320, 320).edit().text("hunter2")
                        .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD),
                view(p, "EditText", 0, 320, 320, 340).edit().text("1234")
                        .inputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD),
                view(p, "EditText", 0, 340, 320, 360).edit().text("1234")
                        .inputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_NORMAL),
                view(p, "EditText", 0, 360, 320, 380).edit().text("alice@example.com")
                        .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS),
                view(p, "TextView", 0, 380, 320, 400).text("two\nlines\r\nhere"),
                view(p, "TextView", 0, 400, 320, 410).text(longText).desc(longText).hint(longText),
                view(p, "Button", 0, 410, 160, 430).click().text("Send").desc("Send"),
                view(p, "Button", 160, 410, 320, 430).click().text("Send").desc("Send the message"),
                view(p, "CheckBox", 0, 430, 160, 450).click().check(true).text("Remember me"),
                Node.of(p, null, 160, 430, 320, 450).click().id("no_package_prefix"),
                Node.of(p, "Button", 0, 450, 160, 470).click().id(p + ":id/"));
        Transcript log = new Transcript();
        A11y a = new A11y();
        a.app("Chat", root);
        log.title("fields, hints and passwords");
        log.text(a.capture("{}"));
        log.title("the same as JSON");
        log.text(a.capture("{\"format\":\"json\"}"));
        Golden.check("tree-fields", log.text());
    }

    @Test
    public void tooMuchForOneTree() throws Exception {
        String p = CHAT;
        Node messages = view(p, "RecyclerView", 0, 40, 320, 420).scroll();
        for (int i = 0; i < 40; i++) {
            messages.add(view(p, "TextView", 0, 40 + i * 9, 320, 49 + i * 9).text("message " + i));
        }
        Node root = view(p, "FrameLayout", 0, 0, 320, 470).add(
                view(p, "ImageButton", 0, 0, 40, 40).click().desc("Back"),
                view(p, "TextView", 40, 0, 320, 40).text("Alice"),
                messages,
                view(p, "EditText", 0, 420, 270, 470).edit().click().hint("Message"),
                view(p, "ImageButton", 270, 420, 320, 470).click().desc("Send"),
                view(p, "TextView", 0, 340, 320, 349).text("jump to latest").click());
        Transcript log = new Transcript();
        A11y a = new A11y();
        a.app("Chat", root);
        log.title("a chat of 40 messages, 12 nodes allowed");
        log.text(a.capture("{\"max_nodes\":12}"));
        log.title("fewer than 10 allowed is 10");
        log.text(a.capture("{\"max_nodes\":1}"));
        log.title("the default allows 120, so all 46 fit");
        log.text(a.captureSummary("{}"));

        Node deep = view(p, "FrameLayout", 0, 0, 320, 470);
        Node at = deep;
        for (int i = 1; i <= 70; i++) {
            Node next = view(p, "FrameLayout", 0, 0, 320, 470).id("level_" + i);
            at.add(next);
            at = next;
        }
        at.add(view(p, "Button", 0, 0, 100, 40).click().text("too deep to see"));
        a.clear().app("Deep", deep);
        log.title("70 levels of nesting, 400 nodes allowed: it stops at level 60");
        String out = a.capture("{\"max_nodes\":400}");
        String[] lines = out.split("\n");
        log.text(lines[0] + "\n" + lines[1] + "\n    ...\n" + lines[lines.length - 1] + "\n");

        Node wide = view(p, "FrameLayout", 0, 0, 320, 470);
        for (int i = 0; i < 2100; i++) {
            wide.add(view(p, "TextView", 0, 0, 100, 40).text("item " + i));
        }
        a.clear().app("Wide", wide);
        log.title("2100 views under one parent: reading stops after 2000, and 300 is the most a tree holds");
        log.text(a.captureSummary("{\"max_nodes\":5000}"));
        Golden.check("tree-cap", log.text());
    }

    @Test
    public void whatIsLeftOut() throws Exception {
        Transcript log = new Transcript();
        A11y a = new A11y();
        BridgeService.getPairingCode(TestApp.app());

        log.title("nothing on screen");
        log.text(a.capture("{}"));
        log.text(a.capture("{\"format\":\"json\"}"));

        Node vault = view(VAULT, "FrameLayout", 0, 0, 320, 470).add(
                view(VAULT, "TextView", 0, 0, 320, 40).text("Master password"));
        a.app("Bitwarden", vault);
        log.title("a password manager is in front");
        log.text(a.capture("{}"));
        log.text(a.capture("{\"format\":\"json\"}"));
        TestApp.prefs().edit().putBoolean("sensitive_guard", false).commit();
        log.title("the same with Sensitive App Guard off");
        log.text(a.capture("{}"));
        TestApp.prefs().edit().putBoolean("sensitive_guard", true).commit();

        a.clear();
        Node chat = view(CHAT, "FrameLayout", 0, 0, 320, 235).add(
                view(CHAT, "TextView", 0, 0, 320, 40).text("Alice"),
                view(VAULT, "FrameLayout", 0, 40, 320, 100).add(
                        view(VAULT, "TextView", 0, 40, 320, 100).text("Autofill with Bitwarden")),
                view(CHAT, "Button", 0, 100, 100, 140).click().text("Send"));
        a.app("Chat", chat);
        log.title("a password manager's view inside another app's window");
        log.text(a.capture("{}"));
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Bitwarden", new Rect(0, 235, 320, 470),
                view(VAULT, "FrameLayout", 0, 235, 320, 470));
        log.title("a password manager in the other half of a split screen");
        log.text(a.capture("{}"));

        a.clear();
        Set<String> hidden = new HashSet<>();
        GuardText.add(hidden, "Your code is 493817");
        GuardText.add(hidden, "Bitwarden");
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", GuardText.freeze(hidden));
        Node shade = view(SYSTEM_UI, "FrameLayout", 0, 0, 320, 470).add(
                view(SYSTEM_UI, "TextView", 0, 0, 320, 30).text("Notifications"),
                view(SYSTEM_UI, "FrameLayout", 0, 30, 320, 90).click().add(
                        view(SYSTEM_UI, "TextView", 0, 30, 320, 50).text("Bitwarden"),
                        view(SYSTEM_UI, "TextView", 0, 50, 320, 90).text("Your code is 493817")),
                view(SYSTEM_UI, "FrameLayout", 0, 90, 320, 150).click().add(
                        view(SYSTEM_UI, "TextView", 0, 90, 320, 110).text("Alice"),
                        view(SYSTEM_UI, "TextView", 0, 110, 320, 150).text("See you at 7")),
                view(SYSTEM_UI, "ImageView", 0, 150, 40, 190).desc("your code is 493817"),
                view(SYSTEM_UI, "EditText", 0, 190, 320, 230).edit().hint("Your code is 493817"));
        Node under = view(CHAT, "FrameLayout", 0, 0, 320, 470).add(
                view(CHAT, "TextView", 0, 0, 320, 40).text("Your code is 493817"));
        AccessibilityWindowInfo shadeWindow =
                a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Notification shade", new Rect(0, 0, 320, 470), shade);
        shadowOf(shadeWindow).setFocused(true);
        AccessibilityWindowInfo chatWindow =
                a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Chat", new Rect(0, 0, 320, 470), under);
        log.title("the notification shade over a chat, with a password manager's notification in it");
        log.text(a.capture("{}"));
        log.text(a.capture("{\"format\":\"json\",\"only_interactive\":false}"));
        shadowOf(shadeWindow).setFocused(false);
        log.title("the shade loses focus: the app window is read, where the same words are the app's own");
        log.text(a.capture("{}"));
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", GuardText.freeze(new HashSet<>()));

        a.clear();
        String own = BridgeService.PACKAGE;
        BridgeService.saveWebhook(TestApp.app(), "https://hooks.example.com/droidpod?token=t0k3n", "s3cr3t-s3cr3t", "");
        Node droidpod = view(own, "FrameLayout", 0, 0, 320, 470).add(
                view(own, "TextView", 0, 0, 320, 40).text("Pairing code"),
                view(own, "TextView", 0, 40, 320, 80).text("123 456").desc("Pairing code 123456"),
                view(own, "EditText", 0, 80, 320, 120).edit().text("https://hooks.example.com/droidpod?token=t0k3n"),
                view(own, "EditText", 0, 120, 320, 160).edit().hint("s3cr3t-s3cr3t").showingHint().text("s3cr3t-s3cr3t"),
                view(own, "Button", 0, 160, 320, 200).click().text("Pause"));
        a.app("DroidPod", droidpod);
        log.title("DroidPod's own screen: the code and the webhook are blanked out");
        log.text(a.capture("{}"));
        a.clear().app("Chat", view(CHAT, "FrameLayout", 0, 0, 320, 470).add(
                view(CHAT, "TextView", 0, 0, 320, 40).text("My code is 123456")));
        log.title("the same digits in another app are that app's own");
        log.text(a.capture("{}"));

        a.clear();
        AccessibilityWindowInfo ime = a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                new Rect(0, 300, 320, 470), view("com.example.keyboard", "FrameLayout", 0, 300, 320, 470));
        a.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, AgentOverlay.WINDOW_TITLE, new Rect(0, 0, 320, 470), null);
        a.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "Some other overlay", new Rect(0, 0, 320, 470),
                view(own, "FrameLayout", 0, 0, 320, 470));
        a.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "Magnifier", new Rect(0, 0, 50, 50),
                view("com.example.magnifier", "FrameLayout", 0, 0, 50, 50));
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Status bar", new Rect(0, 0, 320, 24),
                view(SYSTEM_UI, "FrameLayout", 0, 0, 320, 24));
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Navigation bar", new Rect(0, 446, 320, 470), null);
        a.window(AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER, "A title that is longer than sixty characters, which is where it is cut",
                new Rect(0, 233, 320, 237), null);
        a.app("Chat", view(CHAT, "FrameLayout", 0, 24, 320, 300).add(
                view(CHAT, "EditText", 0, 260, 320, 300).edit().focus().hint("Message")));
        log.title("eight windows: DroidPod's overlays are not listed, the list stops at five, the keyboard is noticed");
        log.text(a.capture("{}"));
        shadowOf(ime).setBoundsInScreen(new Rect());
        log.title("a keyboard window without a size does not count as showing");
        log.text(a.captureSummary("{}"));
        Golden.check("tree-left-out", log.text());
    }

    @Test
    public void whichWindowIsRead() throws Exception {
        Transcript log = new Transcript();
        A11y a = new A11y();
        Node chat = view(CHAT, "FrameLayout", 0, 0, 320, 470).add(view(CHAT, "Button", 0, 0, 100, 40).click().text("Send"));
        Node dialog = view(SETTINGS, "FrameLayout", 40, 100, 280, 300).add(
                view(SETTINGS, "Button", 40, 260, 280, 300).click().text("Allow"));
        Node bar = view(SYSTEM_UI, "FrameLayout", 0, 0, 320, 24).add(view(SYSTEM_UI, "TextView", 0, 0, 60, 24).text("12:00"));

        AccessibilityWindowInfo barWindow = a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Status bar", new Rect(0, 0, 320, 24), bar);
        AccessibilityWindowInfo dialogWindow =
                a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Permission", new Rect(40, 100, 280, 300), dialog);
        AccessibilityWindowInfo chatWindow = a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Chat", new Rect(0, 0, 320, 470), chat);

        log.title("Android names no active root and no window has focus: the first app window");
        log.text(a.capture("{}"));
        shadowOf(chatWindow).setFocused(true);
        log.title("the chat has focus");
        log.text(a.capture("{}"));
        shadowOf(chatWindow).setActive(true);
        shadowOf(chatWindow).setFocused(false);
        shadowOf(barWindow).setFocused(true);
        log.title("the chat is active, the status bar has focus: the tree is the bar's, the package the chat's");
        log.text(a.capture("{}"));
        shadowOf(a.service).setRootInActiveWindow(dialog.info);
        log.title("Android names the dialog's root as the active one");
        log.text(a.capture("{}"));

        a.clear();
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Lock screen", new Rect(0, 0, 320, 470),
                view(SYSTEM_UI, "FrameLayout", 0, 0, 320, 470).add(view(SYSTEM_UI, "TextView", 0, 0, 320, 40).text("Swipe up to unlock")));
        log.title("only a system window: the last app seen in front is still the package");
        log.text(a.capture("{}"));
        a.clear();
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Empty", new Rect(0, 0, 320, 470), null);
        log.title("an app window without content");
        log.text(a.capture("{}"));
        Golden.check("tree-windows", log.text());
    }

    @Test
    public void nodeIds() throws Exception {
        Transcript log = new Transcript();
        A11y a = new A11y();
        Node send = view(CHAT, "Button", 0, 0, 100, 40).click().text("Send").desc("Send message").id(CHAT + ":id/send");
        Node box = view(CHAT, "EditText", 0, 40, 320, 80).edit().text("hello");
        Node secret = view(CHAT, "EditText", 0, 80, 320, 120).edit().password().text("hunter2");
        Node title = view(CHAT, "TextView", 0, 120, 320, 160).text("Alice");
        Node root = view(CHAT, "FrameLayout", 0, 0, 320, 470).add(send, box, secret, title);
        a.app("Chat", root);

        log.title("ids count up within a tree, and every tree starts a new thousand");
        log.text(a.capture("{}"));
        log.text(a.capture("{\"format\":\"json\"}"));
        log.text("  tree_gen_base: " + TestApp.prefs().getInt("tree_gen_base", -1) + "\n");
        log.text(a.capture("{}"));

        log.title("which ids still name a view (the latest tree is the 3000s)");
        log.text(resolve(a, 1002) + resolve(a, 2002) + resolve(a, 3001) + resolve(a, 3004) + resolve(a, 3005)
                + resolve(a, 3000) + resolve(a, 0) + resolve(a, -1) + resolve(a, 103002));

        log.title("after the views change");
        // Robolectric hands the service copies of the nodes, so each change is made on the copy it kept.
        AccessibilityNodeInfo heldSend = held(a, 3001);
        AccessibilityNodeInfo heldTitle = held(a, 3004);
        held(a, 3002).setText("hello there");
        held(a, 3003).setText("");
        log.text("  the field's text changed: " + resolve(a, 3002).trim() + "\n");
        log.text("  the password was cleared: " + resolve(a, 3003).trim() + "\n");
        heldTitle.setText("Bob");
        log.text("  the title's text changed: " + resolve(a, 3004).trim() + "\n");
        heldTitle.setText("Alice");
        log.text("  and changed back: " + resolve(a, 3004).trim() + "\n");
        heldSend.setContentDescription("Send");
        log.text("  the button's description changed: " + resolve(a, 3001).trim() + "\n");
        heldSend.setContentDescription("Send message");
        heldSend.setViewIdResourceName(CHAT + ":id/send_button");
        log.text("  the button's id changed: " + resolve(a, 3001).trim() + "\n");
        heldSend.setViewIdResourceName(CHAT + ":id/send");
        heldSend.setClassName("android.widget.ImageButton");
        log.text("  the button's class changed: " + resolve(a, 3001).trim() + "\n");
        heldSend.setClassName("android.widget.Button");
        heldSend.setClickable(false);
        heldSend.setBoundsInScreen(new Rect(0, 0, 50, 20));
        log.text("  the button moved and cannot be clicked: " + resolve(a, 3001).trim() + "\n");
        heldSend.setVisibleToUser(false);
        log.text("  the button is off screen: " + resolve(a, 3001).trim() + "\n");
        heldSend.setVisibleToUser(true);
        shadowOf(heldSend).setRefreshReturnValue(false);
        log.text("  the button is gone: " + resolve(a, 3001).trim() + "\n");
        shadowOf(heldSend).setRefreshReturnValue(true);

        Node other = view(SETTINGS, "FrameLayout", 0, 0, 320, 470);
        a.clear().app("Settings", other);
        log.text("  another window is in front: " + resolve(a, 3001).trim() + "\n");
        a.clear();
        log.text("  nothing is in front: " + resolve(a, 3001).trim() + "\n");
        Golden.check("tree-node-ids", log.text());
    }

    /** The node the service kept for an id of its latest tree. */
    private static AccessibilityNodeInfo held(A11y a, int nodeId) {
        Object tree = ReflectionHelpers.getField(a.service, "current");
        List<?> entries = ReflectionHelpers.getField(tree, "entries");
        return ReflectionHelpers.getField(entries.get(nodeId % 1000 - 1), "node");
    }

    /** What the service makes of a node id a client sends back. */
    private static String resolve(A11y a, int nodeId) throws Exception {
        Method m = PhoneAccessibilityService.class.getDeclaredMethod("resolveNode", int.class);
        m.setAccessible(true);
        try {
            AccessibilityNodeInfo n = (AccessibilityNodeInfo) m.invoke(a.service, nodeId);
            return "  " + nodeId + " -> " + n.getClassName() + " " + ScreenDump.quote(n.getText()) + "\n";
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof BridgeException)) throw e;
            return "  " + nodeId + " -> " + ((BridgeException) e.getCause()).toJson(true) + "\n";
        }
    }
}
