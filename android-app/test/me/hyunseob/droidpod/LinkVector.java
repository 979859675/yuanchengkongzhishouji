package me.hyunseob.droidpod;

/**
 * One message sealed for the local link with the secret "test-secret" and a
 * fixed nonce. tsfunnel/locallink_test.go holds the same values; a change to
 * the format has to change both.
 */
final class LinkVector {
    static final String AAD = "v1|req|00112233445566778899aabbccddeeff|ffeeddccbbaa99887766554433221100|1800000000000|POST|/rpc";
    static final String PLAINTEXT = "{\"action\":\"status\",\"params\":{}}";
    /** LocalLink.eventTag("test-secret"); tsfunnel/events_test.go holds the same value. */
    static final String EVENT_TAG = "5cae2946109992f5cce33795e11bd9d7";
    static final String SEALED_HEX = "3031323334353637383961627cdfd48c63b63b1574b1c0a15b22ab09b08301c772ca0f2a7c39010f5e05f485657404340e88722b69ecc735844ad2";
}
