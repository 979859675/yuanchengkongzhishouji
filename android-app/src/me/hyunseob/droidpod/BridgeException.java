package me.hyunseob.droidpod;

import java.util.Iterator;
import org.json.JSONObject;

/**
 * A tool failure that is reported to the MCP client as a structured result
 * ({@code outcome}, {@code error_code}, {@code error}) instead of a bare message.
 *
 * <p>{@code not_sent}: rejected before anything reached the device, safe to retry
 * once the cause is fixed. {@code unknown}: the input may have been delivered.
 */
public class BridgeException extends Exception {
    public static final String SENT = "sent";
    public static final String NOT_SENT = "not_sent";
    public static final String UNKNOWN = "unknown";

    public final String code;
    /** Null for read-only tools, where delivery is not a question. */
    public final String outcome;
    /** Ask the dispatcher to attach a freshly captured screen to the error. */
    public boolean attachScreen;
    /** Report the outcome even for a read-only tool. */
    private boolean alwaysOutcome;
    public final JSONObject extra = new JSONObject();

    private BridgeException(String outcome, String code, String message) {
        super(message);
        this.outcome = outcome;
        this.code = code;
    }

    public static BridgeException notSent(String code, String message) {
        return new BridgeException(NOT_SENT, code, message);
    }

    public static BridgeException unknown(String code, String message) {
        return new BridgeException(UNKNOWN, code, message);
    }

    /** Failure of a read-only tool. */
    public static BridgeException failed(String code, String message) {
        return new BridgeException(null, code, message);
    }

    /**
     * A refusal made by a protection on the phone (pause, Sensitive App Guard,
     * DroidPod's own screen). It always answers {@code not_sent}, read-only
     * tools included, so a client can tell it from a failure to read.
     */
    public static BridgeException guarded(String code, String message) {
        BridgeException e = new BridgeException(NOT_SENT, code, message);
        e.alwaysOutcome = true;
        return e;
    }

    /** The refusal for an app covered by Sensitive App Guard. */
    public static BridgeException blockedApp(String pkg) {
        return guarded("blocked_app", pkg + " is protected by Sensitive App Guard.").put("package", pkg);
    }

    public BridgeException withScreen() {
        attachScreen = true;
        return this;
    }

    public BridgeException put(String key, Object value) {
        try {
            extra.put(key, value);
        } catch (Exception ignored) {
        }
        return this;
    }

    public JSONObject toJson(boolean mutating) {
        JSONObject o = new JSONObject();
        try {
            if (mutating || alwaysOutcome) o.put("outcome", outcome != null ? outcome : NOT_SENT);
            o.put("error_code", code);
            o.put("error", getMessage());
            for (Iterator<String> it = extra.keys(); it.hasNext(); ) {
                String k = it.next();
                o.put(k, extra.get(k));
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
