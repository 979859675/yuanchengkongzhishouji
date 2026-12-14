package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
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
    private static final OperationLog operations = new OperationLog(MAX_OPERATIONS);
    /** conversation identity + message -> uptime of the last send. Guarded by itself. */
    private static final Map<String, Long> recentReplies = new LinkedHashMap<>();

    /** notification key -> fingerprint of the content last pushed to the webhook. Guarded by itself. */
    private static final LinkedHashMap<String, String> pushed = new LinkedHashMap<String, String>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_OPERATIONS;
        }
    };

    /**
     * notification key -> the texts of a notification posted by an app that
     * Sensitive App Guard covers. Kept whether or not the guard is on, so that
     * switching it on takes effect at once. Static: the accessibility service
     * reads it, and a listener rebind must not empty it.
     */
    private static final Map<String, Set<String>> protectedByKey = new ConcurrentHashMap<>();
    private static volatile Set<String> protectedTexts = Collections.emptySet();

    /**
     * What the notifications of protected apps say right now (normalized, see
     * {@link GuardText}). The system UI draws these in the shade, on the lock
     * screen and in heads-up banners, where the window's package is not theirs.
     * Empty without notification access: then nothing is known about them.
     */
    static Set<String> protectedTexts() {
        return protectedTexts;
    }

    private static void rebuildProtectedTexts() {
        Set<String> all = new HashSet<>();
        for (Set<String> texts : protectedByKey.values()) all.addAll(texts);
        protectedTexts = GuardText.freeze(all);
    }

    private static void trackProtected(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey();
        Set<String> texts = SensitiveApps.isSensitive(sbn.getPackageName()) ? textsOf(sbn) : null;
        boolean changed = texts == null || texts.isEmpty()
                ? protectedByKey.remove(key) != null
                : !texts.equals(protectedByKey.put(key, texts));
        if (changed) rebuildProtectedTexts();
    }

    /** Every text field a notification can show in the shade. */
    private static Set<String> textsOf(StatusBarNotification sbn) {
        Set<String> out = new HashSet<>();
        try {
            Notification n = sbn.getNotification();
            if (n == null) return out;
            GuardText.add(out, n.tickerText);
            Bundle x = n.extras;
            if (x == null) return out;
            String[] fields = {
                Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_SUMMARY_TEXT, Notification.EXTRA_CONVERSATION_TITLE,
            };
            for (String f : fields) GuardText.add(out, x.getCharSequence(f));
            CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null) {
                for (CharSequence line : lines) GuardText.add(out, line);
            }
            android.os.Parcelable[] messages = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (messages != null) {
                for (android.os.Parcelable m : messages) {
                    if (!(m instanceof Bundle)) continue;
                    GuardText.add(out, ((Bundle) m).getCharSequence("text"));
                    GuardText.add(out, ((Bundle) m).getCharSequence("sender"));
                }
            }
        } catch (Exception ignored) {
            // A notification that cannot be read hides nothing; the rest still does.
        }
        return out;
    }

    private volatile String ackKey;
    private volatile String ackSignal;
    private volatile CountDownLatch ackLatch;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            protectedByKey.clear();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    trackProtected(sbn);
                    recordNotification(sbn);
                }
            }
            rebuildProtectedTexts();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        if (instance == this) instance = null;
        if (DevicePermissions.notificationListenerEnabled(this)) {
            try {
                requestRebind(new ComponentName(this, NotificationBridgeService.class));
            } catch (RuntimeException ignored) {
                // Android may be shutting down the listener manager while it is rebinding.
            }
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn != null) {
            trackProtected(sbn);
            JSONObject recorded = recordNotification(sbn);
            signalAck(sbn.getKey(), "updated");
            // Only a notification that arrives now is pushed. The ones replayed
            // when the listener connects were, or were not, pushed in their time.
            if (recorded != null) pushWebhook(sbn, recorded);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null) {
            if (protectedByKey.remove(sbn.getKey()) != null) rebuildProtectedTexts();
            // A dismissed notification's PendingIntent must not stay replyable forever.
            replyTargets.remove(sbn.getKey());
            synchronized (pushed) {
                pushed.remove(sbn.getKey());
            }
            signalAck(sbn.getKey(), "removed");
        }
    }

    /**
     * Hands a freshly posted notification to the webhook. Apps re-post a
     * notification for many reasons that are not news (a progress bar moving,
     * a silent refresh, a group being re-sorted), so one whose content was
     * already pushed is skipped, and progress notifications are left out.
     */
    private void pushWebhook(StatusBarNotification sbn, JSONObject recorded) {
        try {
            Notification notif = sbn.getNotification();
            Bundle extras = notif.extras;
            if (extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0
                    || extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) {
                return;
            }
            String key = sbn.getKey();
            String title = recorded.optString("title", "");
            String text = recorded.optString("text", "");
            // The time of the newest message tells a second "ok" from a re-post of the first.
            String print = sha8(title + "\n" + text + "\n" + lastMessageTime(extras));
            synchronized (pushed) {
                if (print.equals(pushed.get(key))) return;
            }

            JSONObject n = new JSONObject();
            n.put("id", key);
            n.put("package", sbn.getPackageName());
            n.put("title", title);
            if (recorded.has("room")) n.put("room", recorded.optString("room"));
            n.put("text", text);
            n.put("timestamp", sbn.getPostTime() / 1000);
            n.put("replyable", recorded.has("reply_key"));
            if (recorded.has("reply_key")) n.put("reply_key", recorded.optString("reply_key"));
            // Pause, Sensitive App Guard and the package filter are applied in
            // there. What they hold back is not remembered as pushed.
            if (Webhooks.dispatchNotificationWebhook(this, n)) {
                synchronized (pushed) {
                    pushed.put(key, print);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** The timestamp of the newest MessagingStyle message, or 0 for any other notification. */
    private static long lastMessageTime(Bundle extras) {
        try {
            android.os.Parcelable[] messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (messages == null || messages.length == 0) return 0;
            android.os.Parcelable last = messages[messages.length - 1];
            return last instanceof Bundle ? ((Bundle) last).getLong("time", 0) : 0;
        } catch (Exception e) {
            return 0;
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

    /** Adds sbn to the history and returns what was stored, or null when it is not kept. */
    private JSONObject recordNotification(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (BridgeService.PACKAGE.equals(pkg)) return null;

        Notification notif = sbn.getNotification();
        if (notif == null) return null;
        Bundle extras = notif.extras;
        if (extras == null) return null;

        String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
        String bigText = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String subText = charSeq(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String convTitle = charSeq(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        if (text.isEmpty() && bigText.isEmpty() && title.isEmpty()) return null;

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
            return obj;
        } catch (Exception ignored) {
            return null;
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
        boolean guard = Prefs.sensitiveGuardEnabled(this);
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
     * a repeat returns the first call's result instead of sending again. The
     * id belongs to the client that chose it and to this one message.
     *
     * @param client the paired client that is calling, as tsfunnel names it
     */
    public JSONObject reply(JSONObject p, String client) throws Exception {
        String opId = p.optString("operation_id", "").trim();
        if (opId.isEmpty()) return doReply(p);

        String print = sha8(p.optString("reply_key", "")) + sha8(p.optString("message", ""));
        OperationLog.Claim claim = operations.begin(client, opId, print);
        switch (claim.state) {
            case OperationLog.IN_FLIGHT:
                throw BridgeException.unknown("in_flight",
                        "The first call with this operation_id is still running; nothing was sent again.");
            case OperationLog.DONE:
                return new JSONObject(claim.result).put("duplicate_operation", true);
            case OperationLog.CONFLICT:
                throw BridgeException.notSent("operation_id_conflict",
                        "This operation_id was already used for a different reply; nothing was sent.");
            default:
                break;
        }
        JSONObject result = null;
        try {
            result = doReply(p);
            return result;
        } catch (BridgeException e) {
            if (BridgeException.UNKNOWN.equals(e.outcome)) result = e.toJson(true);
            throw e;
        } finally {
            // A not_sent attempt delivered nothing, so the same id may try again.
            operations.finish(client, opId, print, result == null ? null : result.toString());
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
        if (Prefs.sensitiveGuardEnabled(this) && SensitiveApps.isSensitive(sbn.getPackageName())) {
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
