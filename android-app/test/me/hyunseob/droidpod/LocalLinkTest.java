package me.hyunseob.droidpod;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

final class LocalLinkTest {
    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    /** A receiver on a free loopback port that echoes what it accepted. */
    private static final class Receiver implements AutoCloseable {
        final LocalLink link;
        final ServerSocket server;
        final AtomicInteger ran = new AtomicInteger();

        Receiver(String secret) throws Exception {
            link = new LocalLink(secret);
            server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket sock = server.accept();
                        sock.setSoTimeout(3000);
                        link.serve(sock, (method, path, body) -> {
                            ran.incrementAndGet();
                            return new LocalLink.Answer(202, utf8(method + " " + path + " " + new String(body, StandardCharsets.UTF_8)));
                        });
                    } catch (Exception ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            server.close();
        }
    }

    /** Sends a request written by hand and returns the HTTP status line's code. */
    private static int raw(Receiver r, String path, Map<String, String> headers, byte[] body) throws Exception {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), r.server.getLocalPort())) {
            s.setSoTimeout(3000);
            StringBuilder req = new StringBuilder("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n");
            for (Map.Entry<String, String> h : headers.entrySet()) req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            req.append("Content-Length: ").append(body.length).append("\r\n\r\n");
            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') buf.write(b);
            String[] status = buf.toString("US-ASCII").split(" ");
            return status.length > 1 ? Integer.parseInt(status[1]) : 0;
        }
    }

    private static Map<String, String> headers(String id, String ts, String method) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Link-Id", id);
        h.put("X-Link-Ts", ts);
        h.put("X-Link-Method", method);
        return h;
    }

    static void run() throws Exception {
        // The same vector is checked by tsfunnel (TestLocalLinkVector): a
        // message sealed by either implementation opens in the other.
        LocalLink vector = new LocalLink("test-secret");
        byte[] sealed = hex(LinkVector.SEALED_HEX);
        Check.eq(LinkVector.PLAINTEXT, new String(vector.open(LinkVector.AAD, sealed), StandardCharsets.UTF_8), "shared vector");
        boolean refused = false;
        try {
            vector.open(LinkVector.AAD + "x", sealed);
        } catch (GeneralSecurityException e) {
            refused = true;
        }
        Check.that(refused, "the vector must not open under another aad");
        refused = false;
        try {
            new LocalLink("other-secret").open(LinkVector.AAD, sealed);
        } catch (GeneralSecurityException e) {
            refused = true;
        }
        Check.that(refused, "the vector must not open under another secret");
        Check.eq(LinkVector.EVENT_TAG, LocalLink.eventTag("test-secret"), "event tag vector");

        try (Receiver recv = new Receiver("secret")) {
            LocalLink sender = new LocalLink("secret");
            LocalLink.Answer a = sender.call(recv.base(), "POST", "/rpc", utf8("{\"action\":\"x\"}"), 1000, 3000);
            Check.eq(202, a.status, "round trip status");
            Check.eq("POST /rpc {\"action\":\"x\"}", new String(a.body, StandardCharsets.UTF_8), "round trip body");
            a = sender.call(recv.base(), "GET", "/control/status?after=7", null, 1000, 3000);
            Check.eq("GET /control/status?after=7 ", new String(a.body, StandardCharsets.UTF_8), "GET with a query");
            Check.eq(2, recv.ran.get(), "requests run");

            // A sender with another secret never sends its request.
            try {
                new LocalLink("wrong").call(recv.base(), "POST", "/rpc", utf8("{}"), 1000, 3000);
                Check.that(false, "a call with another secret must fail");
            } catch (LocalLink.LinkException e) {
                Check.that(!e.sent, "a peer that fails the hello is never sent the request");
            }
            try {
                new LocalLink("").call(recv.base(), "POST", "/rpc", utf8("{}"), 1000, 3000);
                Check.that(false, "a call without a secret must fail");
            } catch (LocalLink.LinkException e) {
                Check.that(!e.sent, "no secret, nothing sent");
            }

            // Forged and replayed requests.
            LocalLink good = new LocalLink("secret");
            String instance = recv.link.instance();
            String id = LocalLink.randomHex(16);
            String now = String.valueOf(System.currentTimeMillis());
            byte[] payload = utf8("{\"action\":\"click\"}");
            byte[] ok = good.seal(LocalLink.requestAad(instance, id, now, "POST", "/rpc"), payload);
            Check.eq(200, raw(recv, "/rpc", headers(id, now, "POST"), ok), "a correct request");
            Check.eq(3, recv.ran.get(), "requests run after the correct one");

            String stale = String.valueOf(System.currentTimeMillis() - LocalLink.CLOCK_WINDOW_MS - 60_000);
            String id2 = LocalLink.randomHex(16);
            Check.eq(401, raw(recv, "/rpc", headers(id, now, "POST"), ok), "the same request again");
            Check.eq(401, raw(recv, "/rpc", headers(LocalLink.randomHex(16), now, "POST"), ok), "the same body under a new id");
            Check.eq(401, raw(recv, "/other", headers(id, now, "POST"), ok), "the same body on another path");
            Check.eq(401, raw(recv, "/rpc", headers(id, now, "GET"), ok), "the same body as another method");
            Check.eq(401, raw(recv, "/rpc", headers(LocalLink.randomHex(16), now, "POST"), payload), "no seal at all");
            Map<String, String> old = new LinkedHashMap<>();
            old.put("X-Local-Secret", "secret");
            Check.eq(401, raw(recv, "/rpc", old, payload), "the old secret header");
            Check.eq(401, raw(recv, "/rpc", headers(id2, now, "POST"),
                    new LocalLink("not-the-secret").seal(LocalLink.requestAad(instance, id2, now, "POST", "/rpc"), payload)),
                    "sealed with another key");
            Check.eq(401, raw(recv, "/rpc", headers(id2, now, "POST"),
                    good.seal(LocalLink.requestAad(LocalLink.randomHex(16), id2, now, "POST", "/rpc"), payload)),
                    "sealed for another instance");
            Check.eq(401, raw(recv, "/rpc", headers(id2, stale, "POST"),
                    good.seal(LocalLink.requestAad(instance, id2, stale, "POST", "/rpc"), payload)), "a stale timestamp");
            Map<String, String> huge = headers(id2, now, "POST");
            Check.eq(401, rawWithLength(recv, huge, Integer.MAX_VALUE), "an oversized Content-Length is refused unread");
            Check.eq(3, recv.ran.get(), "no forged request may run");

            // A receiver without a secret accepts nothing.
            try (Receiver open = new Receiver("")) {
                Map<String, String> hello = new LinkedHashMap<>();
                hello.put("X-Link-Nonce", LocalLink.randomHex(16));
                Check.eq(401, raw(open, LocalLink.HELLO_PATH, hello, new byte[0]), "hello without a secret");
            }
        }

        // Ids are remembered while they could be replayed, and no longer.
        LocalLink l = new LocalLink("secret");
        long base = System.currentTimeMillis();
        for (int i = 0; i < LocalLink.MAX_SEEN / 2; i++) Check.that(l.markSeen("old" + i, base, base), "fresh id " + i);
        Check.that(!l.markSeen("old0", base, base), "an id is accepted once");
        long later = base + 3 * LocalLink.CLOCK_WINDOW_MS;
        Check.that(l.markSeen("new", later, later), "a fresh id after the old ones aged out");
        for (int i = 0; i < LocalLink.MAX_SEEN; i++) l.markSeen("live" + i, later, later);
        Check.that(!l.markSeen("one-more", later, later), "the link never forgets a live id to make room");
    }

    /** Claims a body of the given length without sending one. */
    private static int rawWithLength(Receiver r, Map<String, String> headers, long length) throws Exception {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), r.server.getLocalPort())) {
            s.setSoTimeout(3000);
            StringBuilder req = new StringBuilder("POST /rpc HTTP/1.1\r\nHost: 127.0.0.1\r\n");
            for (Map.Entry<String, String> h : headers.entrySet()) req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            req.append("Content-Length: ").append(length).append("\r\n\r\n");
            s.getOutputStream().write(req.toString().getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') buf.write(b);
            String[] status = buf.toString("US-ASCII").split(" ");
            return status.length > 1 ? Integer.parseInt(status[1]) : 0;
        }
    }
}
