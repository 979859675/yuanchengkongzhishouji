package me.hyunseob.droidpod;

import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;

/** BridgeState as text: every field, or only the fields that differ between two states. */
final class StateDump {
    private StateDump() {}

    static Map<String, String> fields(BridgeState s) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (Field f : BridgeState.class.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                out.put(f.getName(), text(f.getName(), f.get(s)));
            }
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    static String all(BridgeState s) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : fields(s).entrySet()) {
            out.append("  ").append(e.getKey()).append(" = ").append(e.getValue()).append('\n');
        }
        return out.toString();
    }

    /** One line per field that changed, or nothing. */
    static String changes(BridgeState before, BridgeState after) {
        Map<String, String> was = fields(before);
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : fields(after).entrySet()) {
            String old = was.get(e.getKey());
            if (!e.getValue().equals(old)) {
                out.append("  ").append(e.getKey()).append(": ").append(old).append(" -> ").append(e.getValue()).append('\n');
            }
        }
        return out.toString();
    }

    private static String text(String name, Object value) {
        if (value instanceof String) return ScreenDump.quote((String) value);
        // Points on the device's clock are written relative to now, which stands still in a test.
        if (name.equals("certProvisioningSince") || name.equals("pairingLockedUntilElapsed")) {
            long at = (Long) value;
            if (at == 0L) return "0";
            long delta = at - SystemClock.elapsedRealtime();
            return delta == 0 ? "now" : delta > 0 ? "now+" + delta + "ms" : "now" + delta + "ms";
        }
        // The key's expiry is a point on the wall clock, which does not stand still: to the nearest minute.
        if (name.equals("tsKeyExpiryAt")) {
            long at = (Long) value;
            if (at == 0L) return "0";
            long minutes = Math.round((at - System.currentTimeMillis() / 1000.0) / 60.0);
            return minutes == 0 ? "now" : minutes > 0 ? "now+" + minutes + "min" : "now" + minutes + "min";
        }
        if (value instanceof Iterable) {
            StringBuilder out = new StringBuilder("[");
            for (Object o : (Iterable<?>) value) {
                if (out.length() > 1) out.append(", ");
                if (o instanceof BridgeState.ConnectedClient) {
                    BridgeState.ConnectedClient c = (BridgeState.ConnectedClient) o;
                    out.append(c.clientId).append('|').append(c.clientName).append('|').append(c.createdAt);
                } else {
                    out.append(o);
                }
            }
            return out.append(']').toString();
        }
        return String.valueOf(value);
    }
}
