package me.hyunseob.droidpod;

import java.io.File;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Text lookup shared by the pure-Java UI/service rules ({@link MainUi},
 * {@link TsEvents}, {@link Alerts}) and the Android runtime. On Android,
 * {@link AndroidStrings} reads the locale's compiled {@code strings.xml};
 * in the plain-JVM tests, {@link #english()} loads {@code res/values/strings.xml}
 * directly so there is only one copy of every English string.
 */
interface UiStrings {
    enum Key {
        TS_STEP_TITLE_FUNNEL("ts_step_title_funnel"),
        TS_STEP_TITLE_TAILNET("ts_step_title_tailnet"),
        TS_STEP_LOGIN_DESC("ts_step_login_desc"),
        TS_STEP_LOGIN_ACTION("ts_step_login_action"),
        TS_STEP_TAILNET_DNS_DESC("ts_step_tailnet_dns_desc"),
        TS_STEP_TAILNET_DNS_ACTION("ts_step_tailnet_dns_action"),
        TS_STEP_HTTPS_DESC("ts_step_https_desc"),
        TS_STEP_FUNNEL_DESC("ts_step_funnel_desc"),
        TS_STEP_FUNNEL_ACTION("ts_step_funnel_action"),
        TS_STEP_SUB_CONNECTED("ts_step_sub_connected"),
        TS_STEP_SUB_CERT_PREFIX("ts_step_sub_cert_prefix"),
        TS_STEP_SUB_OPENING_FUNNEL("ts_step_sub_opening_funnel"),
        TS_STEP_SUB_STARTING_TAILNET("ts_step_sub_starting_tailnet"),
        TS_STEP_SUB_CONNECTING("ts_step_sub_connecting"),
        CERT_WAIT_INITIAL("cert_wait_initial"),
        CERT_WAIT_ELAPSED("cert_wait_elapsed"),
        CERT_WAIT_SLOW("cert_wait_slow"),
        MODE_PUBLIC_FUNNEL("mode_public_funnel"),
        MODE_TAILNET_ONLY("mode_tailnet_only"),
        ACTION_PAUSE("action_pause"),
        ACTION_RESUME("action_resume"),
        ACTION_SIGN_IN("action_sign_in"),
        ACTION_CONFIGURE("action_configure"),
        ACTION_FIX("action_fix"),
        ACTION_CONSOLE("action_console"),
        ACTION_DISMISS("action_dismiss"),
        BANNER_PAUSED_TITLE("banner_paused_title"),
        BANNER_PAUSED_DETAIL("banner_paused_detail"),
        BANNER_RECONNECTING_TITLE("banner_reconnecting_title"),
        BANNER_RECONNECTING_DETAIL("banner_reconnecting_detail"),
        BANNER_LIVE_TITLE("banner_live_title"),
        BANNER_LIVE_DETAIL("banner_live_detail"),
        BANNER_CLIENTS_CHECKING("banner_clients_checking"),
        BANNER_CLIENTS_NONE("banner_clients_none"),
        BANNER_KEY_EXPIRED_TITLE("banner_key_expired_title"),
        BANNER_KEY_EXPIRED_DETAIL("banner_key_expired_detail"),
        BANNER_LOGIN_TITLE("banner_login_title"),
        BANNER_LOGIN_DETAIL("banner_login_detail"),
        BANNER_HTTPS_SETUP_TITLE("banner_https_setup_title"),
        BANNER_FUNNEL_SETUP_TITLE("banner_funnel_setup_title"),
        BANNER_CERT_TITLE("banner_cert_title"),
        BANNER_CERT_DETAIL("banner_cert_detail"),
        BANNER_STARTING_LISTENER_TITLE("banner_starting_listener_title"),
        BANNER_CONNECTING_TITLE("banner_connecting_title"),
        STATUS_STARTING("status_starting"),
        WARNING_ACCESSIBILITY_OFF("warning_accessibility_off"),
        WARNING_ACCESSIBILITY_RECONNECTING("warning_accessibility_reconnecting"),
        WARNING_NOTIFICATION_ACCESS_OFF("warning_notification_access_off"),
        WARNING_NOTIFICATION_LISTENER_RECONNECTING("warning_notification_listener_reconnecting"),
        WARNING_NOTIFICATIONS_OFF("warning_notifications_off"),
        WARNING_BATTERY_RESTRICTED("warning_battery_restricted"),
        WARNING_KEY_EXPIRES_24H("warning_key_expires_24h"),
        PAIRING_LOCK_LESS_THAN_MINUTE("pairing_lock_less_than_minute"),
        MCP_URL_PLACEHOLDER("mcp_url_placeholder"),
        CONNECTION_NAMES_FORMAT("connection_names_format"),
        AGENT_HINT_PAIRED("agent_hint_paired"),
        AGENT_HINT_TAILNET("agent_hint_tailnet"),
        AGENT_HINT_FUNNEL("agent_hint_funnel"),
        PROMPT_SETUP_FUNNEL("prompt_setup_funnel"),
        PROMPT_SETUP_TAILNET("prompt_setup_tailnet"),
        PROMPT_FIRST("prompt_first"),
        CLIENTS_CHECKING("clients_checking"),
        CLIENTS_NONE("clients_none"),
        CLIENTS_CONNECTED_COUNT("clients_connected_count"),
        CLIENTS_CONNECTED_WITH_NAMES("clients_connected_with_names"),
        WEBHOOK_BADGE_OFF("webhook_badge_off"),
        WEBHOOK_BADGE_ON("webhook_badge_on"),
        WEBHOOK_BADGE_PAUSED("webhook_badge_paused"),
        WEBHOOK_STATUS_TESTING("webhook_status_testing"),
        WEBHOOK_STATUS_OFF("webhook_status_off"),
        WEBHOOK_STATUS_PAUSED_IDLE("webhook_status_paused_idle"),
        WEBHOOK_STATUS_ACTIVE_IDLE("webhook_status_active_idle"),
        WEBHOOK_STATUS_PAUSED_LAST("webhook_status_paused_last"),
        CHECKS_SUMMARY_SHOW("checks_summary_show"),
        CHECKS_SUMMARY_HIDE("checks_summary_hide"),
        STATUS_FUNNEL_NOT_ENABLED("status_funnel_not_enabled"),
        STATUS_TAILNET_HTTPS_NOT_ENABLED("status_tailnet_https_not_enabled"),
        STATUS_JOINED_TAILNET_ONLY("status_joined_tailnet_only"),
        STATUS_JOINED_FUNNEL("status_joined_funnel"),
        STATUS_CERT_PROVISIONING("status_cert_provisioning"),
        STATUS_CERT_RETRYING("status_cert_retrying"),
        STATUS_SERVING_FUNNEL("status_serving_funnel"),
        STATUS_SERVING_TAILNET("status_serving_tailnet"),
        STATUS_TS_NEEDS_LOGIN("status_ts_needs_login"),
        STATUS_TS_KEY_EXPIRED("status_ts_key_expired"),
        STATUS_TS_LOGIN_REQUIRED("status_ts_login_required"),
        STATUS_TS_RECONNECTING("status_ts_reconnecting"),
        STATUS_TS_SIGN_IN_BRING_ONLINE("status_ts_sign_in_bring_online"),
        ALERT_KEY_EXPIRED_TITLE("alert_key_expired_title"),
        ALERT_KEY_EXPIRED_BODY("alert_key_expired_body"),
        ALERT_NEEDS_LOGIN_TITLE("alert_needs_login_title"),
        ALERT_NEEDS_LOGIN_BODY("alert_needs_login_body"),
        ALERT_BATTERY_TITLE("alert_battery_title"),
        ALERT_BATTERY_BODY("alert_battery_body"),
        ALERT_KEY_EXPIRING_TITLE("alert_key_expiring_title"),
        ALERT_KEY_EXPIRING_24H("alert_key_expiring_24h"),
        ALERT_BG_KILL_TITLE("alert_bg_kill_title"),
        NOTICE_BG_KILL_LOW_MEMORY("notice_bg_kill_low_memory"),
        NOTICE_BG_KILL_GENERIC("notice_bg_kill_generic");

        final String xmlName;

        Key(String xmlName) {
            this.xmlName = xmlName;
        }
    }

    enum PluralKey {
        BANNER_CLIENTS_COUNT("banner_clients_count"),
        WARNING_KEY_EXPIRES_DAYS("warning_key_expires_days"),
        PAIRING_LOCK_MINUTES("pairing_lock_minutes"),
        ALERT_KEY_EXPIRING_DAYS("alert_key_expiring_days");

        final String xmlName;

        PluralKey(String xmlName) {
            this.xmlName = xmlName;
        }
    }

    String get(Key key, Object... args);

    String plural(PluralKey key, int quantity, Object... args);

    /** English resources read from {@code res/values/strings.xml}, for plain-JVM tests. */
    static UiStrings english() {
        return XmlLoader.INSTANCE;
    }

    /** Loads a single Android {@code strings.xml} file on a plain JVM. */
    final class XmlLoader implements UiStrings {
        static final UiStrings INSTANCE = load(locateDefaultXml());

        private final Map<Key, String> strings;
        private final Map<PluralKey, Map<String, String>> plurals;

        static UiStrings load(File file) {
            return load(file, null);
        }

        static UiStrings load(File file, UiStrings fallback) {
            try {
                DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
                Document doc = dbf.newDocumentBuilder().parse(file);
                Map<String, String> rawStrings = new HashMap<>();
                NodeList strNodes = doc.getElementsByTagName("string");
                for (int i = 0; i < strNodes.getLength(); i++) {
                    Element el = (Element) strNodes.item(i);
                    rawStrings.put(el.getAttribute("name"), unescapeAndroidString(el.getTextContent()));
                }
                Map<String, Map<String, String>> rawPlurals = new HashMap<>();
                NodeList pluralNodes = doc.getElementsByTagName("plurals");
                for (int i = 0; i < pluralNodes.getLength(); i++) {
                    Element el = (Element) pluralNodes.item(i);
                    Map<String, String> items = new HashMap<>();
                    NodeList itemNodes = el.getElementsByTagName("item");
                    for (int j = 0; j < itemNodes.getLength(); j++) {
                        Element item = (Element) itemNodes.item(j);
                        items.put(item.getAttribute("quantity"), unescapeAndroidString(item.getTextContent()));
                    }
                    rawPlurals.put(el.getAttribute("name"), items);
                }

                Map<Key, String> mappedStrings = new EnumMap<>(Key.class);
                for (Key k : Key.values()) {
                    String v = rawStrings.get(k.xmlName);
                    if (v != null) {
                        mappedStrings.put(k, v);
                    } else if (fallback == null) {
                        throw new IllegalStateException("Missing <string name=\"" + k.xmlName + "\"> in " + file);
                    }
                }
                Map<PluralKey, Map<String, String>> mappedPlurals = new EnumMap<>(PluralKey.class);
                for (PluralKey k : PluralKey.values()) {
                    Map<String, String> v = rawPlurals.get(k.xmlName);
                    if (v != null && v.containsKey("other")) {
                        mappedPlurals.put(k, v);
                    } else if (fallback == null) {
                        throw new IllegalStateException("Missing <plurals name=\"" + k.xmlName + "\"> in " + file);
                    }
                }
                return new XmlLoader(mappedStrings, mappedPlurals, fallback);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Could not load " + file, e);
            }
        }

        private final UiStrings fallback;

        private XmlLoader(Map<Key, String> strings, Map<PluralKey, Map<String, String>> plurals, UiStrings fallback) {
            this.strings = strings;
            this.plurals = plurals;
            this.fallback = fallback;
        }

        static File locateResDir() {
            String override = System.getProperty("droidpod.res.dir");
            if (override != null && !override.isEmpty()) return new File(override);
            for (String path : new String[] {
                "android-app/res",
                "res",
                "../android-app/res"
            }) {
                File dir = new File(path);
                if (new File(dir, "values/strings.xml").isFile()) return dir;
            }
            throw new IllegalStateException("Could not locate android-app/res");
        }

        private static File locateDefaultXml() {
            String override = System.getProperty("droidpod.strings.xml");
            if (override != null && !override.isEmpty()) return new File(override);
            return new File(locateResDir(), "values/strings.xml");
        }

        /** Mirrors aapt2's string unescaping and whitespace collapsing rules. */
        static String unescapeAndroidString(String raw) {
            if (raw == null) return "";
            StringBuilder out = new StringBuilder(raw.length());
            boolean inQuotes = false;
            boolean pendingSpace = false;
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '\\' && i + 1 < raw.length()) {
                    if (pendingSpace) {
                        out.append(' ');
                        pendingSpace = false;
                    }
                    char next = raw.charAt(++i);
                    switch (next) {
                        case 'n':
                            out.append('\n');
                            break;
                        case 't':
                            out.append('\t');
                            break;
                        case '\'':
                        case '"':
                        case '\\':
                            out.append(next);
                            break;
                        default:
                            out.append(next);
                            break;
                    }
                } else if (c == '"') {
                    if (pendingSpace) {
                        out.append(' ');
                        pendingSpace = false;
                    }
                    inQuotes = !inQuotes;
                } else if (!inQuotes && Character.isWhitespace(c)) {
                    if (out.length() > 0) pendingSpace = true;
                } else {
                    if (pendingSpace) {
                        out.append(' ');
                        pendingSpace = false;
                    }
                    out.append(c);
                }
            }
            return out.toString();
        }

        @Override
        public String get(Key key, Object... args) {
            String pattern = strings.get(key);
            if (pattern == null && fallback != null) return fallback.get(key, args);
            return args == null || args.length == 0 ? pattern : String.format(Locale.US, pattern, args);
        }

        @Override
        public String plural(PluralKey key, int quantity, Object... args) {
            Map<String, String> items = plurals.get(key);
            if (items == null && fallback != null) return fallback.plural(key, quantity, args);
            String pattern = (quantity == 1 && items.containsKey("one")) ? items.get("one") : items.get("other");
            return args == null || args.length == 0 ? pattern : String.format(Locale.US, pattern, args);
        }

        static String localizeBgKillNotice(String raw, UiStrings s) {
            if (BridgeState.BG_KILL_LOW_MEMORY.equals(raw)) {
                return s.get(Key.NOTICE_BG_KILL_LOW_MEMORY);
            }
            if (BridgeState.BG_KILL_GENERIC.equals(raw)) {
                return s.get(Key.NOTICE_BG_KILL_GENERIC);
            }
            return raw;
        }
    }
}
