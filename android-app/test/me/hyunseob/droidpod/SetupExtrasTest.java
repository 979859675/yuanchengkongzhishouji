package me.hyunseob.droidpod;

final class SetupExtrasTest {
    static void run() {
        Check.eq("my-phone", SetupExtras.cleanHostname("  My-Phone "), "hostname is trimmed and lower-cased");
        Check.eq("phoneevilexample", SetupExtras.cleanHostname("phone.evil.example"), "dots are dropped");
        Check.eq("a", SetupExtras.cleanHostname("--a--"), "leading and trailing hyphens are dropped");
        Check.eq("", SetupExtras.cleanHostname("\n \t"), "nothing usable is empty");
        Check.eq("", SetupExtras.cleanHostname(null), "null is empty");
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 200; i++) longName.append('a');
        Check.eq(SetupExtras.MAX_HOSTNAME, SetupExtras.cleanHostname(longName.toString()).length(), "hostname is one DNS label");

        Check.that(SetupExtras.isAuthKey("tskey-auth-kABCdef12CNTRL-abcdefghijklmnop"), "an auth key");
        Check.that(SetupExtras.isAuthKey("tskey-client-kABCdef12CNTRL-abcdef?ephemeral=false&preauthorized=true"), "an OAuth client key with options");
        Check.that(!SetupExtras.isAuthKey(null), "null");
        Check.that(!SetupExtras.isAuthKey(""), "empty");
        Check.that(!SetupExtras.isAuthKey("tskey-"), "prefix alone");
        Check.that(!SetupExtras.isAuthKey("password123456"), "no tskey- prefix");
        Check.that(!SetupExtras.isAuthKey("tskey-auth-abc def"), "a space");
        Check.that(!SetupExtras.isAuthKey("tskey-auth-abc\nTS_MODE=funnel"), "a line break");
        StringBuilder longKey = new StringBuilder("tskey-");
        for (int i = 0; i < SetupExtras.MAX_AUTH_KEY; i++) longKey.append('a');
        Check.that(!SetupExtras.isAuthKey(longKey.toString()), "too long");
    }
}
