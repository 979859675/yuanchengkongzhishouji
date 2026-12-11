package me.hyunseob.droidpod;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers what became of the calls that carried an operation_id, so that a
 * retry gets the first call's result instead of acting twice.
 *
 * <p>An id is chosen by the caller, so it means something only together with
 * who chose it and what it was chosen for. The entry is therefore keyed by the
 * client as well, and it remembers a fingerprint of the request: the same id
 * from another client is a different operation, and the same id with another
 * request is refused rather than answered with a result that is not its own.
 * Plain Java, so it runs in the JVM tests.
 */
final class OperationLog {
    /** Nothing known under this id: the caller goes ahead and must call {@link #finish}. */
    static final int FRESH = 0;
    /** The first call with this id has not come back yet. */
    static final int IN_FLIGHT = 1;
    /** The first call finished; {@link Claim#result} is what it returned. */
    static final int DONE = 2;
    /** The id was used before, by the same client, for a different request. */
    static final int CONFLICT = 3;

    static final class Claim {
        final int state;
        final String result;

        Claim(int state, String result) {
            this.state = state;
            this.result = result;
        }
    }

    private static final class Entry {
        final String print;
        /** Null while in flight. */
        final String result;

        Entry(String print, String result) {
            this.print = print;
            this.result = result;
        }
    }

    private final LinkedHashMap<String, Entry> entries;

    OperationLog(final int max) {
        entries = new LinkedHashMap<String, Entry>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > max;
            }
        };
    }

    private static String key(String client, String id) {
        // Length-prefixed, so no choice of id can run into another client's entries.
        String c = client == null ? "" : client;
        return c.length() + ":" + c + id;
    }

    /**
     * Claims id for a request with this fingerprint.
     *
     * @param client who is calling; empty when unknown, which is a caller of its own
     */
    synchronized Claim begin(String client, String id, String print) {
        String k = key(client, id);
        Entry e = entries.get(k);
        if (e == null) {
            entries.put(k, new Entry(print, null));
            return new Claim(FRESH, null);
        }
        if (!e.print.equals(print)) return new Claim(CONFLICT, null);
        return e.result == null ? new Claim(IN_FLIGHT, null) : new Claim(DONE, e.result);
    }

    /**
     * Ends a {@link #FRESH} claim.
     *
     * @param result what to hand to a retry, or null when nothing was
     *     delivered, so that the same id may try again
     */
    synchronized void finish(String client, String id, String print, String result) {
        String k = key(client, id);
        if (result == null) entries.remove(k);
        else entries.put(k, new Entry(print, result));
    }
}
