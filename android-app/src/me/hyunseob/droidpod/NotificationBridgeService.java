package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

public class NotificationBridgeService extends NotificationListenerService {
    public static volatile NotificationBridgeService instance;

    private static final long DUPLICATE_WINDOW_MS = 60_000;
    private static final long ACK_WAIT_MS = 2000;
    private static final int MAX_OPERATIONS = 200;
    /** Separates the notification key from the conversation identity inside a reply_key. */
    private static final char KEY_SEP = '~';

    /** The conversation a replyable notification belongs to, as it was when read. */
    private static class ReplyTarget {
        final Notification.Action action;
        final RemoteInput[] remoteInputs;
        final String packageName;
        final String title;
        final String room;
        /** Hash of package + conversation; part of the reply_key handed to the client. */
        final String identity;

        ReplyTarget(Notification.Action action, RemoteInput[] remoteInputs, String packageName,
                String title, String room, String identity) {
            this.action = action;
            this.remoteInputs = remoteInputs;
            this.packageName = packageName;
            this.title = title;
            this.room = room;
            this.identity = identity;
        }
    }

    private final List<JSONObject> history = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, ReplyTarget> replyTargets = new ConcurrentHashMap<>();

    // Static: these must outlive a listener rebind, and tsfunnel restarts never touch them.
    private static final Object IN_FLIGHT = new Object();
    /** operation_id -> IN_FLIGHT or the finished result (String). Guarded by itself. */
    private static final LinkedHashMap<String, Object> operations = new LinkedHashMap<String, Object>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
            return size() > MAX_OPERATIONS;
        }
    };
    /** conversation identity + message -> uptime of the last send. Guarded by itself. */
    private static final Map<String, Long> recentReplies = new LinkedHashMap<>();

    private volatile String ackKey;
    private volatile String ackSignal;
    private volatile CountDownLatch ackLatch;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    recordNotification(sbn);
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        if (instance == this) instance = null;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn != null) {
            recordNotification(sbn);
            signalAck(sbn.getKey(), "updated");
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null) {
            // A dismissed notification's PendingIntent must not stay replyable forever.
            replyTargets.remove(sbn.getKey());
            signalAck(sbn.getKey(), "removed");
        }
    }

    private void signalAck(String key, String signal) {
        CountDownLatch latch = ackLatch;
        if (latch != null && key.equals(ackKey)) {
            ackSignal = signal;
            latch.countDown();
        }
    }

    private static String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private static String sha8(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * Reads the reply target a notification currently offers. Its identity is
     * the app's own conversation id (shortcutId) when it has one, since a title
     * can be the sender's name and change with every message.
     */
    private static ReplyTarget targetOf(StatusBarNotification sbn) {
        Notification notif = sbn.getNotification();
        if (notif == null || notif.actions == null || notif.extras == null) return null;
        for (Notification.Action act : notif.actions) {
            RemoteInput[] inputs = act.getRemoteInputs();
            if (inputs == null || inputs.length == 0 || act.actionIntent == null) continue;
            Bundle extras = notif.extras;
            String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
            String room = charSeq(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
            if (room.isEmpty()) room = charSeq(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
            String shortcut = Build.VERSION.SDK_INT >= 26 && notif.getShortcutId() != null
                    ? notif.getShortcutId() : "";
            String conversation = !shortcut.isEmpty() ? "s:" + shortcut
                    : !room.isEmpty() ? "r:" + room : "t:" + title;
            return new ReplyTarget(act, inputs, sbn.getPackageName(), title, room,
                    sha8(sbn.getPackageName() + "\n" + conversation));
        }
        return null;
    }

    private static String replyKey(String sbnKey, ReplyTarget t) {
        return sbnKey + KEY_SEP + t.identity;
    }

    private void recordNotification(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (BridgeService.PACKAGE.equals(pkg)) return;

        Notification notif = sbn.getNotification();
        if (notif == null) return;
        Bundle extras = notif.extras;
        if (extras == null) return;

        String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
        String bigText = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String subText = charSeq(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String convTitle = charSeq(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        if (text.isEmpty() && bigText.isEmpty() && title.isEmpty()) return;

        String key = sbn.getKey();
        ReplyTarget target = targetOf(sbn);
        if (target != null) replyTargets.put(key, target);
        else replyTargets.remove(key);

        try {
            JSONObject obj = new JSONObject();
            obj.put("key", key);
            obj.put("package", pkg);
            obj.put("posted_at", sbn.getPostTime());
            if (!title.isEmpty()) obj.put("title", title);
            if (!convTitle.isEmpty()) obj.put("room", convTitle);
            else if (!subText.isEmpty()) obj.put("room", subText);
            obj.put("text", !bigText.isEmpty() ? bigText : text);
            if (target != null) obj.put("reply_key", replyKey(key, target));

            synchronized (history) {
                history.add(obj);
                while (history.size() > 200) {
                    history.remove(0);
                }
            }
        } catch (Exception ignored) {
        }
    }

    public JSONObject getNotifications(String pkgFilter, int limit, boolean onlyReplyable) throws Exception {
        Set<String> activeKeys = new HashSet<>();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    activeKeys.add(sbn.getKey());
                    if (!replyTargets.containsKey(sbn.getKey())) {
                        recordNotification(sbn);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // Targets whose notification is gone can no longer be replied to.
        replyTargets.keySet().retainAll(activeKeys);

        int max = Math.max(1, Math.min(limit, 100));
        // Checked on every read, so the switch in the app takes effect at once
        // for notifications that were recorded before it was flipped.
        boolean guard = BridgeService.sensitiveGuardEnabled(this);
        JSONArray arr = new JSONArray();
        Set<String> seen = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();

        synchronized (history) {
            for (int i = history.size() - 1; i >= 0 && arr.length() < max; i--) {
                JSONObject item = history.get(i);
                String pkg = item.optString("package", "");
                String key = item.optString("key");
                // Newest first: only the latest entry of a key is what the shade shows now.
                boolean latest = seenKeys.add(key);
                if (guard && SensitiveApps.isSensitive(pkg)) continue;
                if (pkgFilter != null && !pkgFilter.isEmpty() && !pkg.contains(pkgFilter)) continue;
                // Only a key that still names the same conversation is offered for replying.
                String replyKey = item.optString("reply_key", "");
                ReplyTarget target = replyTargets.get(key);
                boolean replyable = latest && target != null && replyKey.equals(replyKey(key, target));
                if (onlyReplyable && !replyable) continue;
                if (!seen.add(key + "|" + item.optLong("posted_at") + "|" + item.optString("text"))) continue;

                JSONObject out = new JSONObject();
                out.put("package", pkg);
                out.put("posted_at", item.optLong("posted_at"));
                if (item.has("title")) out.put("title", item.optString("title"));
                if (item.has("room")) out.put("room", item.optString("room"));
                out.put("text", item.optString("text"));
                out.put("active", latest && activeKeys.contains(key));
                out.put("replyable", replyable);
                if (replyable) out.put("reply_key", replyKey);
                arr.put(out);
            }
        }

        JSONObject out = new JSONObject();
        out.put("count", arr.length());
        out.put("notifications", arr);
        return out;
    }

    /**
     * Sends a RemoteInput reply. With an operation_id the call is idempotent:
     * a repeat returns the first call's result instead of sending again.
     */
    public JSONObject reply(JSONObject p) throws Exception {
        String opId = p.optString("operation_id", "").trim();
        if (opId.isEmpty()) return doReply(p);

        synchronized (operations) {
            Object prev = operations.get(opId);
            if (prev == IN_FLIGHT) {
                throw BridgeException.unknown("in_flight",
                        "The first call with this operation_id is still running; nothing was sent again.");
            }
            if (prev != null) {
                return new JSONObject((String) prev).put("duplicate_operation", true);
            }
            operations.put(opId, IN_FLIGHT);
        }
        JSONObject result = null;
        try {
            result = doReply(p);
            return result;
        } catch (BridgeException e) {
            if (BridgeException.UNKNOWN.equals(e.outcome)) result = e.toJson(true);
            throw e;
        } finally {
            synchronized (operations) {
                // A not_sent attempt delivered nothing, so the same id may try again.
                if (result != null) operations.put(opId, result.toString());
                else operations.remove(opId);
            }
        }
    }

    private JSONObject doReply(JSONObject p) throws Exception {
        String replyKey = p.optString("reply_key", "");
        String message = p.optString("message", "");
        if (replyKey.isEmpty()) throw BridgeException.notSent("invalid_args", "reply_key is required.");
        if (message.isEmpty()) throw BridgeException.notSent("invalid_args", "message is required.");

        int sep = replyKey.lastIndexOf(KEY_SEP);
        if (sep <= 0) {
            throw BridgeException.notSent("notification_gone", "This reply_key is not valid.");
        }
        String sbnKey = replyKey.substring(0, sep);
        String identity = replyKey.substring(sep + 1);

        // Re-read the live notification right before sending: the key may now
        // belong to another conversation, or to nothing at all.
        StatusBarNotification[] active = getActiveNotifications(new String[] {sbnKey});
        StatusBarNotification sbn = active != null && active.length > 0 ? active[0] : null;
        if (sbn == null) {
            replyTargets.remove(sbnKey);
            throw BridgeException.notSent("notification_gone", "That notification is no longer active.");
        }
        if (BridgeService.sensitiveGuardEnabled(this) && SensitiveApps.isSensitive(sbn.getPackageName())) {
            throw BridgeException.blockedApp(sbn.getPackageName());
        }
        ReplyTarget target = targetOf(sbn);
        if (target == null) {
            replyTargets.remove(sbnKey);
            throw BridgeException.notSent("not_replyable", "That notification no longer offers a reply action.");
        }
        replyTargets.put(sbnKey, target);
        if (!target.identity.equals(identity)) {
            throw BridgeException.notSent("notification_changed",
                            "That notification now belongs to a different conversation.")
                    .put("current_title", target.title)
                    .put("current_room", target.room);
        }

        String dupKey = target.identity + "\n" + message;
        long nowMs = SystemClock.elapsedRealtime();
        synchronized (recentReplies) {
            for (Iterator<Long> it = recentReplies.values().iterator(); it.hasNext(); ) {
                if (nowMs - it.next() > DUPLICATE_WINDOW_MS) it.remove();
            }
            Long last = recentReplies.get(dupKey);
            if (last != null && !p.optBoolean("allow_duplicate", false)) {
                throw BridgeException.notSent("duplicate_suspected",
                                "The same message went to this conversation " + (nowMs - last) / 1000 + "s ago.")
                        .put("seconds_ago", (nowMs - last) / 1000);
            }
        }

        Intent fillIn = new Intent();
        Bundle results = new Bundle();
        for (RemoteInput ri : target.remoteInputs) {
            results.putCharSequence(ri.getResultKey(), message);
        }
        RemoteInput.addResultsToIntent(target.remoteInputs, fillIn, results);
        if (Build.VERSION.SDK_INT >= 28) {
            RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT);
        }

        CountDownLatch latch = new CountDownLatch(1);
        ackSignal = null;
        ackKey = sbnKey;
        ackLatch = latch;
        try {
            try {
                target.action.actionIntent.send(this, 0, fillIn);
            } catch (PendingIntent.CanceledException e) {
                replyTargets.remove(sbnKey);
                throw BridgeException.notSent("notification_gone", "The app cancelled that reply action.");
            }
            synchronized (recentReplies) {
                recentReplies.put(dupKey, nowMs);
            }
            // Delivery to the app is done; an updated or dismissed notification
            // is the app saying it handled the reply.
            boolean acked = latch.await(ACK_WAIT_MS, TimeUnit.MILLISECONDS);

            JSONObject out = new JSONObject();
            out.put("outcome", BridgeException.SENT);
            out.put("package", target.packageName);
            if (!target.title.isEmpty()) out.put("title", target.title);
            if (!target.room.isEmpty()) out.put("room", target.room);
            out.put("app_acknowledged", acked);
            if (acked) out.put("ack_signal", ackSignal);
            return out;
        } finally {
            ackLatch = null;
            ackKey = null;
        }
    }
}
