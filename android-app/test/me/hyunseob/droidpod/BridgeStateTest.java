package me.hyunseob.droidpod;

import java.util.concurrent.CountDownLatch;

final class BridgeStateTest {
    static void run() throws Exception {
        BridgeState start = BridgeState.get();
        Check.eq("Starting…", start.lastStatus, "the first state carries the starting status");
        Check.eq(-1, start.clientCount, "and no client count yet");
        Check.that(start.tsOnline && start.webhookLastOk, "and nothing to warn about");

        // Fields changed in one update arrive together, and a value a reader
        // already holds does not move under it.
        BridgeState before = BridgeState.get();
        BridgeState after = BridgeState.update(bs -> {
            bs.mcpUrl = "https://phone.example.ts.net/mcp";
            bs.funnelReady = true;
        });
        Check.eq("", before.mcpUrl, "an earlier snapshot keeps its link");
        Check.that(!before.funnelReady, "and its readiness");
        Check.eq("https://phone.example.ts.net/mcp", after.mcpUrl, "update returns the new state");
        Check.that(after == BridgeState.get(), "which is the one readers get");
        Check.eq("Starting…", after.lastStatus, "fields an update does not name stay as they were");

        // An update sees the state the update before it left.
        BridgeState.update(bs -> bs.pairingFailures = 0);
        int threads = 8;
        int perThread = 2000;
        CountDownLatch go = new CountDownLatch(1);
        boolean[] torn = new boolean[1];
        Thread[] writers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            writers[i] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int n = 0; n < perThread; n++) {
                    BridgeState.update(bs -> {
                        bs.pairingFailures = bs.pairingFailures + 1;
                        bs.pairingLockedUntilElapsed = bs.pairingFailures;
                    });
                    BridgeState seen = BridgeState.get();
                    if (seen.pairingLockedUntilElapsed != seen.pairingFailures) torn[0] = true;
                }
            });
            writers[i].start();
        }
        go.countDown();
        for (Thread w : writers) w.join();
        Check.eq(threads * perThread, BridgeState.get().pairingFailures, "no update is lost between threads");
        Check.that(!torn[0], "and no reader sees half of an update");

        BridgeState.update(bs -> {
            bs.mcpUrl = "";
            bs.funnelReady = false;
            bs.pairingFailures = 0;
            bs.pairingLockedUntilElapsed = 0L;
        });
    }
}
