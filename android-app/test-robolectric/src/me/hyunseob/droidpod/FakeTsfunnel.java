package me.hyunseob.droidpod;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/**
 * Stands in for the Go process on its control port. It speaks the real sealed
 * link (LocalLink) with the app's secret, records every request the app sends
 * and answers with what the test set.
 */
final class FakeTsfunnel implements AutoCloseable {
    private static final int CONTROL_PORT = 18788;

    private final ServerSocket server;
    private final LocalLink link = new LocalLink(TestApp.linkSecret());
    private final List<String> requests = new ArrayList<>();
    private final Map<String, Object[]> answers = new HashMap<>();
    private volatile boolean closed;
    private String heldPath;
    private boolean held;

    /** The fake that is listening now, if any; TestApp.settle asks it whether a request is held back. */
    static volatile FakeTsfunnel current;

    FakeTsfunnel() throws IOException {
        server = new ServerSocket(CONTROL_PORT, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!closed) {
                try {
                    Socket sock = server.accept();
                    // A thread each: a request that is held back must not keep the next one waiting.
                    Thread one = new Thread(() -> {
                        try {
                            link.serve(sock, this::handle);
                        } catch (Exception e) {
                            // A caller that could not prove the secret, or went away.
                        }
                    }, "fake-tsfunnel-request");
                    one.setDaemon(true);
                    one.start();
                } catch (IOException e) {
                    // Closed, or one bad connection; the loop ends on close.
                }
            }
        }, "fake-tsfunnel");
        t.setDaemon(true);
        t.start();
        current = this;
    }

    /** Keeps the next request on this path unanswered until release(), to look at the app while it waits. */
    synchronized FakeTsfunnel hold(String path) {
        heldPath = path;
        held = false;
        return this;
    }

    synchronized boolean holding() {
        return heldPath != null;
    }

    /** Returns once the held request has arrived. */
    synchronized void awaitHeld() {
        long end = System.currentTimeMillis() + 20_000;
        try {
            while (heldPath != null && !held) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new AssertionError("no request arrived on " + heldPath);
                wait(left);
            }
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    /** Answers the held request. */
    synchronized void release() {
        heldPath = null;
        held = false;
        notifyAll();
    }

    private synchronized void holdIfAsked(String path) throws InterruptedException {
        if (!path.equals(heldPath)) return;
        held = true;
        notifyAll();
        while (path.equals(heldPath)) wait();
    }

    /** What to answer on a path from now on. Paths without an answer get 404. */
    FakeTsfunnel answer(String path, int status, String json) {
        synchronized (answers) {
            answers.put(path, new Object[] {status, json});
        }
        return this;
    }

    /** GET /control/status answers 200 with this JSON. */
    FakeTsfunnel status(String json) {
        return answer("/control/status", 200, json);
    }

    private LocalLink.Answer handle(String method, String path, byte[] body) throws Exception {
        String text = new String(body, StandardCharsets.UTF_8);
        synchronized (requests) {
            // Keys in the order the app put them.
            requests.add(method + " " + path + (text.isEmpty() ? "" : " " + shorten(new JSONObject(text).toString())));
        }
        holdIfAsked(path);
        Object[] a;
        synchronized (answers) {
            a = answers.get(path);
        }
        if (a == null) return new LocalLink.Answer(404, "{\"ok\":false,\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
        return new LocalLink.Answer((Integer) a[0], ((String) a[1]).getBytes(StandardCharsets.UTF_8));
    }

    /** A long text value keeps its start and its length, so a clipped notification still fits on a line. */
    private static String shorten(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"\\\\]{100,})\"").matcher(json);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String v = m.group(1);
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    "\"" + v.substring(0, 16) + "(… " + v.length() + " characters, ends " + v.substring(v.length() - 4) + ")\""));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** The requests received since the last call, one per line, each indented. */
    String takeRequests() {
        StringBuilder out = new StringBuilder();
        synchronized (requests) {
            for (String r : requests) out.append("  sent to tsfunnel: ").append(r).append('\n');
            requests.clear();
        }
        return out.toString();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        if (current == this) current = null;
        release();
        server.close();
    }
}
