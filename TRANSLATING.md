# Translating DroidPod

Thank you for helping translate DroidPod! User-facing text lives in two places:

1. **Android app UI** — [`android-app/res/values/strings.xml`](android-app/res/values/strings.xml)
2. **Browser OAuth consent & Device Flow pages** — [`tsfunnel/i18n/en.json`](tsfunnel/i18n/en.json)

MCP tool descriptions, JSON-RPC error codes, `phone_status` issues, and internal logs stay English so MCP clients and bug reports remain consistent across locales.

## Adding a new language

1. **Android app strings**
   - Copy `android-app/res/values/strings.xml` to `android-app/res/values-<qualifier>/strings.xml`
     (for example: `values-es/strings.xml` for Spanish, `values-zh-rCN/strings.xml` for Simplified Chinese, `values-ja/strings.xml` for Japanese).
   - Remove entries marked `translatable="false"` from your translated file.
   - Keep format placeholders (`%1$s`, `%1$d`, `%2$s`) and their types intact; you may reorder numbered placeholders to fit your language's grammar.
   - Escape apostrophes (`\'`) and ampersands (`&amp;`) per Android XML rules.
   - Add your BCP 47 locale tag (for example `es`, `zh-CN`, `ja`) to [`android-app/res/xml/locales_config.xml`](android-app/res/xml/locales_config.xml) so Android 13+ per-app language settings list it.

2. **Browser OAuth pages** (optional, or in the same PR)
   - Copy `tsfunnel/i18n/en.json` to `tsfunnel/i18n/<lang>.json` using lowercase BCP 47 tags (for example `es.json`, `zh-cn.json`, `ja.json`).
   - Keep `%s` and `%d` placeholders intact. Do not add HTML tags to translations (they are escaped automatically).
   - `tsfunnel` embeds every `tsfunnel/i18n/*.json` file at build time and selects the best match from the browser's `Accept-Language` header, falling back to English for any missing key.

3. **Keep protocol terms untranslated**
   - Keep product and protocol names such as `DroidPod`, `Tailscale`, `Funnel`, `MagicDNS`, `Tailnet`, `MCP`, `OAuth 2.0`, `PKCE S256`, `HMAC-SHA256`, `Let's Encrypt`, and prompt identifiers (`RFC 8628`, `urn:ietf:params:oauth:grant-type:device_code`, `phone:read`, `phone_status`) intact.

## Validating your translation

Run the translation check script from the repository root:

```bash
python3 scripts/check-i18n.py
```

Partial translations are welcome — any untranslated key automatically falls back to English. The validator checks XML/JSON syntax, unknown keys, format placeholders, and `locales_config.xml` registration.
