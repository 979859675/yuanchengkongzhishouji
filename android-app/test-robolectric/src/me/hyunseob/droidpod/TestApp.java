package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;

/**
 * The app as a test sees it: a fresh install before each test, and switches
 * for what Android would otherwise decide (permissions, enabled services).
 *
 * Robolectric gives every test a new Application and empty preferences, but
 * the app's classes are loaded once, so what they keep in static fields has
 * to be put back by hand. This is the one place that knows those fields.
 */
final class TestApp {
    private TestApp() {}

    /** The pairing code every test starts with; a real install draws a random one. */
    static final String PAIRING_CODE = "123456";

    static Application app() {
        return RuntimeEnvironment.getApplication();
    }

    static SharedPreferences prefs() {
        return app().getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    /** A fresh install: nothing granted, nothing stored, no service running. */
    static void reset() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Locale.setDefault(Locale.US);
        settle();
        prefs().edit().clear().putString(Prefs.KEY_PAIRING_CODE, PAIRING_CODE).commit();
        BridgeState.update(e -> {
            e.funnelReady = false;
            e.mcpUrl = "";
            e.authUrl = "";
            e.lastStatus = "Starting…";
            e.setupError = "";
            e.funnelHelpUrl = "";
            e.certProvisioning = false;
            e.certProvisioningSince = 0L;
            e.serviceRunning = false;
            e.tsOnline = true;
            e.tsBackendState = "";
            e.tsKeyExpired = false;
            e.tsKeyExpiryAt = 0L;
            e.tsKeyExpiringSoon = false;
            e.powerSaveMode = false;
            e.backgroundDataRestricted = false;
            e.recentBackgroundKillNotice = "";
            e.clientCount = -1;
            e.clientNames = "";
            e.connectedClients = Collections.<BridgeState.ConnectedClient>emptyList();
            e.pairingLockedUntilElapsed = 0L;
            e.pairingFailures = 0;
            e.webhookLast = "";
            e.webhookLastOk = true;
        });
        ReflectionHelpers.setStaticField(BridgeService.class, "lastAlertKey", "");
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", null);
        ReflectionHelpers.setStaticField(ControlClient.class, "webhookLastAt", -1L);
        ReflectionHelpers.setStaticField(RpcDispatcher.class, "busyWith", "");
        ReflectionHelpers.setStaticField(Prefs.class, "pairingCodePattern", null);
        ReflectionHelpers.setStaticField(Prefs.class, "webhookRedactions", new String[0]);
        Collection<?> journal = ReflectionHelpers.getStaticField(RpcDispatcher.class, "journal");
        synchronized (journal) {
            journal.clear();
        }
        PhoneAccessibilityService.lastPackage = "";
        allow(false, false, false, false);
    }

    /** What the setup screen checks: notifications, the accessibility service, notification access, battery. */
    static void allow(boolean notifications, boolean accessibility, boolean listener, boolean battery) {
        if (notifications) shadowOf(app()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        else shadowOf(app()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);
        Settings.Secure.putInt(app().getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED,
                accessibility ? 1 : 0);
        Settings.Secure.putString(app().getContentResolver(), "enabled_accessibility_services",
                accessibility ? new ComponentName(app(), PhoneAccessibilityService.class).flattenToString() : "");
        Settings.Secure.putString(app().getContentResolver(), "enabled_notification_listeners",
                listener ? new ComponentName(app(), NotificationBridgeService.class).flattenToString() : "");
        // Keep connection state separate from the persisted Android Settings grants.
        PhoneAccessibilityService.instance =
                accessibility ? Robolectric.buildService(PhoneAccessibilityService.class).get() : null;
        NotificationBridgeService.instance =
                listener ? Robolectric.buildService(NotificationBridgeService.class).get() : null;
        PowerManager pm = (PowerManager) app().getSystemService(Context.POWER_SERVICE);
        shadowOf(pm).setIgnoringBatteryOptimizations(app().getPackageName(), battery);
    }

    /** The secret the app shares with tsfunnel in this process. */
    static String linkSecret() {
        return ReflectionHelpers.getStaticField(BridgeService.class, "localSecret");
    }

    /** The threads MainActivity starts for a call that blocks; it names each of them. */
    private static final String[] ACTIVITY_THREADS = {
        "droidpod-revoke-one", "droidpod-revoke", "droidpod-pairing-unlock", "droidpod-webhook-test"
    };

    /**
     * Lets everything the app started run to its end, so what a test records
     * next does not depend on timing: clicks waiting on the main thread, the
     * activity's own threads, the service's control and webhook queues, and
     * what any of those posted back to the main thread.
     *
     * While the fake tsfunnel is holding a request back, the thread that sent
     * it cannot end; then this waits only until the request has arrived.
     */
    static void settle() {
        shadowOf(Looper.getMainLooper()).idle();
        FakeTsfunnel fake = FakeTsfunnel.current;
        if (fake != null && fake.holding()) {
            fake.awaitHeld();
        } else {
            try {
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    for (String name : ACTIVITY_THREADS) {
                        if (!t.getName().equals(name)) continue;
                        t.join(20_000);
                        if (t.isAlive()) throw new AssertionError(name + " did not finish");
                    }
                }
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        shadowOf(Looper.getMainLooper()).idle();
        for (String pool : new String[] {"controlPool", "webhookPool"}) {
            Class<?> owner = pool.equals("controlPool") ? ControlClient.class : Webhooks.class;
            ExecutorService executor = ReflectionHelpers.getStaticField(owner, pool);
            try {
                executor.submit(() -> { }).get(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException("the app's " + pool + " did not finish", e);
            }
        }
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** A BridgeService that Android has not started: its methods can be called, nothing runs in the background. */
    static BridgeService service() {
        return Robolectric.buildService(BridgeService.class).get();
    }

    /** What BridgeService.instance is: the running service, as its static methods see it. */
    static void running(BridgeService service) {
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", service);
    }
}
