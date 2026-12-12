package me.hyunseob.droidpod;

import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Drives BridgeService the way its two callers do, without the Go process:
 * an event is a line tsfunnel printed, a call is an RPC it forwarded. The
 * service is built but not started, so nothing runs in the background.
 */
final class Bridge {
    final BridgeService service = TestApp.service();
    private final Transcript log;

    Bridge(Transcript log) {
        this.log = log;
    }

    /** One event line from tsfunnel, with what the service did about it. */
    Bridge says(String event) {
        log.step("tsfunnel says: " + event);
        ReflectionHelpers.callInstanceMethod(service, "handleTsEvent", ClassParameter.from(String.class, event));
        log.effects();
        return this;
    }

    /** One RPC, as tsfunnel forwards a tool call: the answer on one line, then what else happened. */
    Bridge call(String action, String params) {
        log.step(action + " " + params);
        log.text("  answers: " + stable(dispatch(action, params).toString()));
        if (mutating(action)) log.text("  journal: " + stable(lastJournalEntry()));
        log.effects();
        return this;
    }

    /** The same, with the answer spread over lines: for answers with many fields. */
    Bridge callPretty(String action, String params) {
        log.step(action + " " + params);
        try {
            for (String line : stable(dispatch(action, params).toString(2)).split("\n")) log.text("  " + line);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        log.effects();
        return this;
    }

    JSONObject dispatch(String action, String params) {
        try {
            return ReflectionHelpers.callInstanceMethod(service.rpc, "dispatch",
                    ClassParameter.from(String.class, action),
                    ClassParameter.from(JSONObject.class, new JSONObject(params)),
                    ClassParameter.from(long.class, SystemClock.uptimeMillis() + 5000L),
                    ClassParameter.from(String.class, "Claude"),
                    ClassParameter.from(long.class, 30_000L));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Whether the service takes itself to be running: what onCreate sets and onDestroy clears. */
    Bridge running(boolean running) {
        ReflectionHelpers.setField(service, "running", running);
        return this;
    }

    /** Starts the loop that launches tsfunnel and reads what it prints, as onCreate does. */
    Bridge startSupervisor() {
        ReflectionHelpers.callInstanceMethod(service.supervisor, "startTsFunnelSupervisor");
        return this;
    }

    /** Android reports a change of the network, as the service's network callback hears it. */
    Bridge networkChanged(String reason, boolean force) {
        ReflectionHelpers.callInstanceMethod(service.supervisor, "scheduleNetworkPush",
                ClassParameter.from(String.class, reason), ClassParameter.from(boolean.class, force));
        return this;
    }

    /** What the service does once a change of the network has settled. */
    Bridge pushNetwork(String reason, boolean force) {
        ReflectionHelpers.callInstanceMethod(service.supervisor, "pushNetworkSnapshot",
                ClassParameter.from(String.class, reason), ClassParameter.from(boolean.class, force));
        return this;
    }

    private static boolean mutating(String action) {
        java.util.Set<String> set = ReflectionHelpers.getStaticField(RpcDispatcher.class, "MUTATING");
        return set.contains(action);
    }

    private static String lastJournalEntry() {
        try {
            JSONArray all = ReflectionHelpers.callStaticMethod(RpcDispatcher.class, "journalJson");
            return all.length() == 0 ? "(empty)" : all.getJSONObject(all.length() - 1).toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Without the values that differ from run to run: times of day and durations. */
    static String stable(String json) {
        return json.replaceAll("\"(ts|took_ms|tailscale_key_expiry_at)\":(\\s*)\\d+", "\"$1\":$2<$1>");
    }
}
