package me.hyunseob.droidpod;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * The Java end of the local link as a small program, so tsfunnel's tests can
 * talk to the real implementation (TestLocalLinkJavaInterop in
 * tsfunnel/locallink_test.go). The secret comes from LINK_SECRET.
 *
 * <pre>
 * LocalLinkPeer serve              listens on a free loopback port, prints "PORT=n",
 *                                  answers each request with "method path body" as status 202
 * LocalLinkPeer call base method path body
 *                                  sends one request, prints "status body"
 * </pre>
 */
public final class LocalLinkPeer {
    public static void main(String[] args) throws Exception {
        LocalLink link = new LocalLink(System.getenv("LINK_SECRET"));
        if (args.length == 1 && "serve".equals(args[0])) {
            try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
                System.out.println("PORT=" + server.getLocalPort());
                System.out.flush();
                while (true) {
                    Socket sock = server.accept();
                    sock.setSoTimeout(5000);
                    try {
                        link.serve(sock, (method, path, body) -> new LocalLink.Answer(202,
                                (method + " " + path + " " + new String(body, StandardCharsets.UTF_8))
                                        .getBytes(StandardCharsets.UTF_8)));
                    } catch (Exception e) {
                        System.err.println("serve: " + e);
                    }
                }
            }
        }
        if (args.length == 5 && "call".equals(args[0])) {
            try {
                LocalLink.Answer a = link.call(args[1], args[2], args[3], args[4].getBytes(StandardCharsets.UTF_8), 2000, 5000);
                System.out.println(a.status + " " + new String(a.body, StandardCharsets.UTF_8));
            } catch (LocalLink.LinkException e) {
                System.out.println("LINK_ERROR sent=" + e.sent + " " + e.getMessage());
                System.exit(3);
            }
            return;
        }
        System.err.println("usage: LocalLinkPeer serve | call <base> <method> <path> <body>");
        System.exit(2);
    }
}
