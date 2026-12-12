package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The app's half of the check on the files in contract/: what tsfunnel and
 * the app agree on. tsfunnel's half is tsfunnel/contract_test.go.
 */
@RunWith(RobolectricTestRunner.class)
public class ContractTest {
    @Before
    public void freshInstall() {
        TestApp.reset();
    }

    /** One of the contract tables: a row per line, fields separated by " | ". */
    private static List<String[]> rows(String name, int fields) throws Exception {
        File file = new File(System.getProperty("contract.dir", "../contract"), name);
        List<String[]> rows = new ArrayList<>();
        for (String line : new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).split("\n")) {
            if (line.trim().isEmpty() || line.startsWith("#")) continue;
            String[] row = line.split(" \\| ", -1);
            assertEquals(name + ": fields in \"" + line + "\"", fields, row.length);
            rows.add(row);
        }
        assertFalse(name + " lists nothing", rows.isEmpty());
        return rows;
    }

    @Test
    public void toolActionsMatchTheContract() throws Exception {
        Set<String> mutating = ReflectionHelpers.getStaticField(RpcDispatcher.class, "MUTATING");
        Set<String> overlay = ReflectionHelpers.getStaticField(RpcDispatcher.class, "OVERLAY_ACTIONS");
        Set<String> inputs = new TreeSet<>();
        Set<String> onScreen = new TreeSet<>();
        for (String[] row : rows("tool-actions.txt", 4)) {
            String action = row[1];
            assertTrue(action + ": input must be yes or no", row[2].equals("yes") || row[2].equals("no"));
            assertTrue(action + ": screen must be none, read or control",
                    row[3].equals("none") || row[3].equals("read") || row[3].equals("control"));
            if (row[2].equals("yes")) inputs.add(action);
            if (!row[3].equals("none")) onScreen.add(action);
        }
        assertEquals("the actions the app treats as inputs (RpcDispatcher.MUTATING)", inputs, new TreeSet<>(mutating));
        assertEquals("the actions the app shows the control indicator for (RpcDispatcher.OVERLAY_ACTIONS)",
                onScreen, new TreeSet<>(overlay));
    }

    @Test
    public void eventsMatchTheContract() throws Exception {
        BridgeService service = TestApp.service();
        for (String[] row : rows("events.txt", 3)) {
            String name = row[0];
            String example = row[2];
            assertTrue(name + ": the app column must be handles or ignores", row[1].equals("handles") || row[1].equals("ignores"));
            assertTrue(name + ": the example must start with the event's name", example.startsWith(name));
            // An event that only clears something shows on a state that has it set, and the other way round.
            boolean acted = changes(service, example, false) | changes(service, example, true);
            assertEquals("the app acts on " + example, row[1].equals("handles"), acted);
        }
    }

    /** Whether the service changes its state or its status on this event, from a fresh or a troubled state. */
    private static boolean changes(BridgeService service, String event, boolean troubled) {
        TestApp.reset();
        if (troubled) {
            BridgeState.update(e -> {
                e.tsOnline = false;
                e.mcpUrl = "https://old.tail1234.ts.net/mcp";
                e.setupError = "an earlier error";
                e.funnelHelpUrl = "https://login.tailscale.com/f/earlier";
                e.certProvisioning = true;
                e.certProvisioningSince = 1L;
            });
        }
        String before = StateDump.all(BridgeState.get());
        ReflectionHelpers.callInstanceMethod(service, "handleTsEvent", ClassParameter.from(String.class, event));
        return !before.equals(StateDump.all(BridgeState.get()));
    }
}
