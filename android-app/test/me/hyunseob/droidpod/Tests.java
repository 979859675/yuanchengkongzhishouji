package me.hyunseob.droidpod;

/** Runs the plain-JVM tests: android-app/test.sh. */
public final class Tests {
    public static void main(String[] args) throws Exception {
        LocalLinkTest.run();
        SafeUrlsTest.run();
        SetupExtrasTest.run();
        GuardTextTest.run();
        OperationLogTest.run();
        BridgeStateTest.run();
        RulesTest.run();
        MainUiTest.run();
        System.out.println(Check.checks + " checks, " + Check.failures + " failed");
        if (Check.failures > 0) System.exit(1);
    }
}
