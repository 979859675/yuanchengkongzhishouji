package me.hyunseob.droidpod;

import android.content.ComponentName;
import android.provider.Settings;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Android grants persist in Settings independently of a service binding in this process. */
@RunWith(RobolectricTestRunner.class)
public class DevicePermissionsTest {
    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    @Test
    public void notificationListenerGrantDoesNotDependOnConnectedInstance() {
        TestApp.allow(false, false, true, false);
        NotificationBridgeService.instance = null;

        assertTrue(DevicePermissions.notificationListenerEnabled(TestApp.app()));
    }

    @Test
    public void notificationListenerRequiresTheDroidPodComponent() {
        Settings.Secure.putString(TestApp.app().getContentResolver(), "enabled_notification_listeners",
                new ComponentName("another.app", "another.app.Listener").flattenToString());
        assertFalse(DevicePermissions.notificationListenerEnabled(TestApp.app()));

        Settings.Secure.putString(TestApp.app().getContentResolver(), "enabled_notification_listeners",
                new ComponentName(TestApp.app(), NotificationBridgeService.class).flattenToString());
        assertTrue(DevicePermissions.notificationListenerEnabled(TestApp.app()));
    }

    @Test
    public void accessibilityGrantRequiresGlobalSwitchAndDroidPodComponent() {
        TestApp.allow(false, true, false, false);
        PhoneAccessibilityService.instance = null;
        assertTrue(DevicePermissions.accessibilityEnabled(TestApp.app()));

        Settings.Secure.putInt(TestApp.app().getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        assertFalse(DevicePermissions.accessibilityEnabled(TestApp.app()));

        Settings.Secure.putInt(TestApp.app().getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
        Settings.Secure.putString(TestApp.app().getContentResolver(), "enabled_accessibility_services",
                new ComponentName("another.app", "another.app.Service").flattenToString());
        assertFalse(DevicePermissions.accessibilityEnabled(TestApp.app()));
    }
}
