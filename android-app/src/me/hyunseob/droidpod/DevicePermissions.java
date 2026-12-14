package me.hyunseob.droidpod;

import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.text.TextUtils;

/** Reads the permissions the user granted in Android Settings, independently of service binding. */
final class DevicePermissions {
    private static final String ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners";
    private static final String ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services";

    private DevicePermissions() {
    }

    /**
     * Whether Android has the NotificationListenerService component enabled.
     * A permission can remain enabled while Android is still rebinding the service,
     * so callers must not infer this from NotificationBridgeService.instance.
     */
    static boolean notificationListenerEnabled(Context context) {
        if (context == null) return false;
        return componentEnabled(context, ENABLED_NOTIFICATION_LISTENERS,
                new ComponentName(context, NotificationBridgeService.class));
    }

    /**
     * Whether Android has the accessibility component enabled. This is the
     * persisted user grant, not whether the service happens to be connected
     * in this process at the moment.
     */
    static boolean accessibilityEnabled(Context context) {
        if (context == null) return false;
        try {
            if (Settings.Secure.getInt(context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
        return componentEnabled(context, ENABLED_ACCESSIBILITY_SERVICES,
                new ComponentName(context, PhoneAccessibilityService.class));
    }

    private static boolean componentEnabled(Context context, String setting, ComponentName expected) {
        if (context == null) return false;
        try {
            String value = Settings.Secure.getString(context.getContentResolver(), setting);
            if (TextUtils.isEmpty(value)) return false;
            for (String item : value.split(":")) {
                ComponentName enabled = ComponentName.unflattenFromString(item);
                if (expected.equals(enabled)) return true;
            }
        } catch (RuntimeException ignored) {
            // Settings can be temporarily unavailable while the system is starting.
        }
        return false;
    }
}
