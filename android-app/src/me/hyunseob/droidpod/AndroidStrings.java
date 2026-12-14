package me.hyunseob.droidpod;

import android.content.Context;

/**
 * {@link UiStrings} backed by Android's compiled resources, so {@link MainUi},
 * {@link TsEvents} and {@link Alerts} follow the device or per-app locale.
 */
final class AndroidStrings implements UiStrings {
    private final Context ctx;

    private AndroidStrings(Context ctx) {
        this.ctx = ctx;
    }

    static UiStrings of(Context ctx) {
        return new AndroidStrings(ctx);
    }

    @Override
    public String get(Key key, Object... args) {
        int id = stringRes(key);
        return args == null || args.length == 0 ? ctx.getString(id) : ctx.getString(id, args);
    }

    @Override
    public String plural(PluralKey key, int quantity, Object... args) {
        int id = pluralRes(key);
        return args == null || args.length == 0
                ? ctx.getResources().getQuantityString(id, quantity)
                : ctx.getResources().getQuantityString(id, quantity, args);
    }

    private static int stringRes(Key key) {
        switch (key) {
            case TS_STEP_TITLE_FUNNEL: return R.string.ts_step_title_funnel;
            case TS_STEP_TITLE_TAILNET: return R.string.ts_step_title_tailnet;
            case TS_STEP_LOGIN_DESC: return R.string.ts_step_login_desc;
            case TS_STEP_LOGIN_ACTION: return R.string.ts_step_login_action;
            case TS_STEP_TAILNET_DNS_DESC: return R.string.ts_step_tailnet_dns_desc;
            case TS_STEP_TAILNET_DNS_ACTION: return R.string.ts_step_tailnet_dns_action;
            case TS_STEP_HTTPS_DESC: return R.string.ts_step_https_desc;
            case TS_STEP_FUNNEL_DESC: return R.string.ts_step_funnel_desc;
            case TS_STEP_FUNNEL_ACTION: return R.string.ts_step_funnel_action;
            case TS_STEP_SUB_CONNECTED: return R.string.ts_step_sub_connected;
            case TS_STEP_SUB_CERT_PREFIX: return R.string.ts_step_sub_cert_prefix;
            case TS_STEP_SUB_OPENING_FUNNEL: return R.string.ts_step_sub_opening_funnel;
            case TS_STEP_SUB_STARTING_TAILNET: return R.string.ts_step_sub_starting_tailnet;
            case TS_STEP_SUB_CONNECTING: return R.string.ts_step_sub_connecting;
            case CERT_WAIT_INITIAL: return R.string.cert_wait_initial;
            case CERT_WAIT_ELAPSED: return R.string.cert_wait_elapsed;
            case CERT_WAIT_SLOW: return R.string.cert_wait_slow;
            case MODE_PUBLIC_FUNNEL: return R.string.mode_public_funnel;
            case MODE_TAILNET_ONLY: return R.string.mode_tailnet_only;
            case ACTION_PAUSE: return R.string.action_pause;
            case ACTION_RESUME: return R.string.action_resume;
            case ACTION_SIGN_IN: return R.string.action_sign_in;
            case ACTION_CONFIGURE: return R.string.action_configure;
            case ACTION_FIX: return R.string.action_fix;
            case ACTION_CONSOLE: return R.string.action_console;
            case ACTION_DISMISS: return R.string.action_dismiss;
            case BANNER_PAUSED_TITLE: return R.string.banner_paused_title;
            case BANNER_PAUSED_DETAIL: return R.string.banner_paused_detail;
            case BANNER_RECONNECTING_TITLE: return R.string.banner_reconnecting_title;
            case BANNER_RECONNECTING_DETAIL: return R.string.banner_reconnecting_detail;
            case BANNER_LIVE_TITLE: return R.string.banner_live_title;
            case BANNER_LIVE_DETAIL: return R.string.banner_live_detail;
            case BANNER_CLIENTS_CHECKING: return R.string.banner_clients_checking;
            case BANNER_CLIENTS_NONE: return R.string.banner_clients_none;
            case BANNER_KEY_EXPIRED_TITLE: return R.string.banner_key_expired_title;
            case BANNER_KEY_EXPIRED_DETAIL: return R.string.banner_key_expired_detail;
            case BANNER_LOGIN_TITLE: return R.string.banner_login_title;
            case BANNER_LOGIN_DETAIL: return R.string.banner_login_detail;
            case BANNER_HTTPS_SETUP_TITLE: return R.string.banner_https_setup_title;
            case BANNER_FUNNEL_SETUP_TITLE: return R.string.banner_funnel_setup_title;
            case BANNER_CERT_TITLE: return R.string.banner_cert_title;
            case BANNER_CERT_DETAIL: return R.string.banner_cert_detail;
            case BANNER_STARTING_LISTENER_TITLE: return R.string.banner_starting_listener_title;
            case BANNER_CONNECTING_TITLE: return R.string.banner_connecting_title;
            case STATUS_STARTING: return R.string.status_starting;
            case WARNING_ACCESSIBILITY_OFF: return R.string.warning_accessibility_off;
            case WARNING_ACCESSIBILITY_RECONNECTING: return R.string.warning_accessibility_reconnecting;
            case WARNING_NOTIFICATION_ACCESS_OFF: return R.string.warning_notification_access_off;
            case WARNING_NOTIFICATION_LISTENER_RECONNECTING: return R.string.warning_notification_listener_reconnecting;
            case WARNING_NOTIFICATIONS_OFF: return R.string.warning_notifications_off;
            case WARNING_BATTERY_RESTRICTED: return R.string.warning_battery_restricted;
            case WARNING_KEY_EXPIRES_24H: return R.string.warning_key_expires_24h;
            case PAIRING_LOCK_LESS_THAN_MINUTE: return R.string.pairing_lock_less_than_minute;
            case MCP_URL_PLACEHOLDER: return R.string.mcp_url_placeholder;
            case CONNECTION_NAMES_FORMAT: return R.string.connection_names_format;
            case AGENT_HINT_PAIRED: return R.string.agent_hint_paired;
            case AGENT_HINT_TAILNET: return R.string.agent_hint_tailnet;
            case AGENT_HINT_FUNNEL: return R.string.agent_hint_funnel;
            case PROMPT_SETUP_FUNNEL: return R.string.prompt_setup_funnel;
            case PROMPT_SETUP_TAILNET: return R.string.prompt_setup_tailnet;
            case PROMPT_FIRST: return R.string.prompt_first;
            case CLIENTS_CHECKING: return R.string.clients_checking;
            case CLIENTS_NONE: return R.string.clients_none;
            case CLIENTS_CONNECTED_COUNT: return R.string.clients_connected_count;
            case CLIENTS_CONNECTED_WITH_NAMES: return R.string.clients_connected_with_names;
            case WEBHOOK_BADGE_OFF: return R.string.webhook_badge_off;
            case WEBHOOK_BADGE_ON: return R.string.webhook_badge_on;
            case WEBHOOK_BADGE_PAUSED: return R.string.webhook_badge_paused;
            case WEBHOOK_STATUS_TESTING: return R.string.webhook_status_testing;
            case WEBHOOK_STATUS_OFF: return R.string.webhook_status_off;
            case WEBHOOK_STATUS_PAUSED_IDLE: return R.string.webhook_status_paused_idle;
            case WEBHOOK_STATUS_ACTIVE_IDLE: return R.string.webhook_status_active_idle;
            case WEBHOOK_STATUS_PAUSED_LAST: return R.string.webhook_status_paused_last;
            case CHECKS_SUMMARY_SHOW: return R.string.checks_summary_show;
            case CHECKS_SUMMARY_HIDE: return R.string.checks_summary_hide;
            case STATUS_FUNNEL_NOT_ENABLED: return R.string.status_funnel_not_enabled;
            case STATUS_TAILNET_HTTPS_NOT_ENABLED: return R.string.status_tailnet_https_not_enabled;
            case STATUS_JOINED_TAILNET_ONLY: return R.string.status_joined_tailnet_only;
            case STATUS_JOINED_FUNNEL: return R.string.status_joined_funnel;
            case STATUS_CERT_PROVISIONING: return R.string.status_cert_provisioning;
            case STATUS_CERT_RETRYING: return R.string.status_cert_retrying;
            case STATUS_SERVING_FUNNEL: return R.string.status_serving_funnel;
            case STATUS_SERVING_TAILNET: return R.string.status_serving_tailnet;
            case STATUS_TS_NEEDS_LOGIN: return R.string.status_ts_needs_login;
            case STATUS_TS_KEY_EXPIRED: return R.string.status_ts_key_expired;
            case STATUS_TS_LOGIN_REQUIRED: return R.string.status_ts_login_required;
            case STATUS_TS_RECONNECTING: return R.string.status_ts_reconnecting;
            case STATUS_TS_SIGN_IN_BRING_ONLINE: return R.string.status_ts_sign_in_bring_online;
            case ALERT_KEY_EXPIRED_TITLE: return R.string.alert_key_expired_title;
            case ALERT_KEY_EXPIRED_BODY: return R.string.alert_key_expired_body;
            case ALERT_NEEDS_LOGIN_TITLE: return R.string.alert_needs_login_title;
            case ALERT_NEEDS_LOGIN_BODY: return R.string.alert_needs_login_body;
            case ALERT_BATTERY_TITLE: return R.string.alert_battery_title;
            case ALERT_BATTERY_BODY: return R.string.alert_battery_body;
            case ALERT_KEY_EXPIRING_TITLE: return R.string.alert_key_expiring_title;
            case ALERT_KEY_EXPIRING_24H: return R.string.alert_key_expiring_24h;
            case ALERT_BG_KILL_TITLE: return R.string.alert_bg_kill_title;
            case NOTICE_BG_KILL_LOW_MEMORY: return R.string.notice_bg_kill_low_memory;
            case NOTICE_BG_KILL_GENERIC: return R.string.notice_bg_kill_generic;
        }
        throw new IllegalArgumentException("Unhandled key: " + key);
    }

    private static int pluralRes(PluralKey key) {
        switch (key) {
            case BANNER_CLIENTS_COUNT: return R.plurals.banner_clients_count;
            case WARNING_KEY_EXPIRES_DAYS: return R.plurals.warning_key_expires_days;
            case PAIRING_LOCK_MINUTES: return R.plurals.pairing_lock_minutes;
            case ALERT_KEY_EXPIRING_DAYS: return R.plurals.alert_key_expiring_days;
        }
        throw new IllegalArgumentException("Unhandled plural key: " + key);
    }
}
