package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/** The main screen, started the way Android starts it, on the JVM. */
@RunWith(RobolectricTestRunner.class)
public class MainActivityTest {

    @Test
    public void firstLaunchShowsSetupAndStartsTheService() {
        Application app = RuntimeEnvironment.getApplication();
        // A fresh install: nothing granted, nothing stored.
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);

        // Created only, not resumed: resuming starts the once-a-second refresh,
        // which talks to the Go process from a background thread.
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        String screen = ScreenDump.of(activity);
        System.out.println(screen);

        assertTrue(screen, screen.contains("Text \"DroidPod\""));
        assertTrue(screen, screen.contains("\"Finish setup\""));
        assertTrue(screen, screen.contains("\"0 of 5 ready\""));
        assertTrue(screen, screen.contains("\"Home\""));
        assertTrue(screen, screen.contains("\"Settings\""));

        Intent started = shadowOf(app).getNextStartedService();
        assertNotNull("opening the app starts the bridge service", started);
        assertEquals(BridgeService.class.getName(), started.getComponent().getClassName());
    }
}
