package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The apps Sensitive App Guard keeps remote clients out of: their screens are
 * not read, captured or touched, they are not launched, and their
 * notifications are neither listed nor answered.
 *
 * <p>An entry is a full package name, or a prefix ending in {@code .*} that
 * covers the package of that name and everything below it. The list is a
 * safety net for well-known apps, not a guarantee: an app that is missing
 * here is not protected. Add entries in the group they belong to.
 */
final class SensitiveApps {
    private SensitiveApps() {
    }

    private static final String[] PASSWORD_MANAGERS = {
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "keepass2android.*",
        "com.kunzisoft.keepass.*",
        "proton.android.pass",
    };

    private static final String[] AUTHENTICATORS = {
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "com.beemdevelopment.aegis",
        "org.fedorahosted.freeotp",
        "com.yubico.yubioath",
        "com.bitwarden.authenticator",
        "com.twofasapp",
        "com.okta.android.auth",
    };

    private static final String[] WALLETS_PAYMENTS_BANKING = {
        // Wallets and payments
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.revolut.revolut",
        "com.transferwise.android",
        "com.kakaopay.app",
        // Crypto
        "com.coinbase.android",
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "com.binance.dev",
        // Banks
        "viva.republica.toss",
        "com.kakaobank.channel",
        "com.kbankwith.smartbank",
        "com.kbstar.*",
        "com.kbcard.*",
        "com.shinhan.*",
        "com.wooribank.*",
        "com.hanabank.*",
        "com.ibk.*",
        "nh.smart.*",
        "com.chase.*",
        "com.wf.wellsfargomobile",
        "com.infonow.bofa",
        "com.citi.citimobile",
    };

    private static final Set<String> EXACT = new HashSet<>();
    private static final List<String> PREFIXES = new ArrayList<>();

    static {
        for (String[] group : new String[][] {PASSWORD_MANAGERS, AUTHENTICATORS, WALLETS_PAYMENTS_BANKING}) {
            for (String entry : group) {
                if (entry.endsWith(".*")) {
                    String stem = entry.substring(0, entry.length() - 2);
                    EXACT.add(stem);
                    PREFIXES.add(stem + ".");
                } else {
                    EXACT.add(entry);
                }
            }
        }
    }

    /** Whether pkg is on the list. Matching is exact: "com.venmo" does not cover "com.venmoney". */
    static boolean isSensitive(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (EXACT.contains(pkg)) return true;
        for (String prefix : PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }
        return false;
    }
}
