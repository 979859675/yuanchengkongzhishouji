package me.hyunseob.droidpod;

final class OperationLogTest {
    static void run() {
        OperationLog log = new OperationLog(3);

        Check.eq(OperationLog.FRESH, log.begin("alice", "op-1", "hello").state, "first use of an id goes ahead");
        Check.eq(OperationLog.IN_FLIGHT, log.begin("alice", "op-1", "hello").state, "a retry during the first call waits");
        log.finish("alice", "op-1", "hello", "{\"outcome\":\"sent\"}");
        OperationLog.Claim again = log.begin("alice", "op-1", "hello");
        Check.eq(OperationLog.DONE, again.state, "a retry after the first call is answered from the log");
        Check.eq("{\"outcome\":\"sent\"}", again.result, "with the first call's result");

        Check.eq(OperationLog.CONFLICT, log.begin("alice", "op-1", "goodbye").state,
                "the same id for another message is refused, not answered with the old result");
        Check.eq(OperationLog.DONE, log.begin("alice", "op-1", "hello").state, "the refusal leaves the entry alone");

        Check.eq(OperationLog.FRESH, log.begin("bob", "op-1", "hello").state,
                "another client's id is another operation, even for the same message");
        log.finish("bob", "op-1", "hello", null);
        Check.eq(OperationLog.FRESH, log.begin("bob", "op-1", "something else").state,
                "an attempt that delivered nothing frees its id");
        log.finish("bob", "op-1", "something else", "{}");

        // "1:a" + "bc" and "2:ab" + "c" must not meet.
        Check.eq(OperationLog.FRESH, log.begin("a", "bc", "p").state, "client a, id bc");
        Check.eq(OperationLog.FRESH, log.begin("ab", "c", "p").state, "client ab, id c");
        Check.eq(OperationLog.FRESH, log.begin("", "op-1", "hello").state, "an unknown caller is a caller of its own");

        // Capacity 3: alice's entry was the eldest and is gone by now.
        Check.eq(OperationLog.FRESH, log.begin("alice", "op-1", "goodbye").state, "old entries make room");
    }
}
