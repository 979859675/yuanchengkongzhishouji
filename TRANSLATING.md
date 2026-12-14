# Translating DroidPod

Thank you for helping translate DroidPod! User-facing text lives in three places:

1. **Android app UI** — [`android-app/res/values/strings.xml`](android-app/res/values/strings.xml)
2. **Browser OAuth consent & Device Flow pages** — [`tsfunnel/i18n/en.json`](tsfunnel/i18n/en.json)
3. **Website & install page** — [`docs/i18n/en.json`](docs/i18n/en.json) and [`docs/i18n/languages.json`](docs/i18n/languages.json)

## What stays English

- **Protocol & diagnostics:** MCP tool descriptions, JSON-RPC error codes, `phone_status` issues, and internal logs stay English so MCP clients and bug reports remain consistent across locales.
- **Repository documentation:** [`README.md`](README.md), `docs/*.md`, and [`SKILL.md`](SKILL.md) stay English as a single source of truth so setup steps, security warnings, and agent instructions do not drift across translations.

## Adding a new language

You can translate one surface or all three in the same PR.

1. **Android app strings**
   - Copy `android-app/res/values/strings.xml` to `android-app/res/values-<qualifier>/strings.xml`
     (for example: `values-es/strings.xml` for Spanish, `values-zh-rCN/strings.xml` for Simplified Chinese, `values-ja/strings.xml` for Japanese).
   - Remove entries marked `translatable="false"` from your translated file.
   - Keep format placeholders (`%1$s`, `%1$d`, `%2$s`) and their types intact; you may reorder numbered placeholders to fit your language's grammar.
   - Escape apostrophes (`\'`) and ampersands (`&amp;`) per Android XML rules.
   - Add your BCP 47 locale tag (for example `es`, `zh-CN`, `ja`) to [`android-app/res/xml/locales_config.xml`](android-app/res/xml/locales_config.xml) so Android 13+ per-app language settings list it.

2. **Browser OAuth pages**
   - Copy `tsfunnel/i18n/en.json` to `tsfunnel/i18n/<lang>.json` using lowercase BCP 47 tags (for example `es.json`, `zh-cn.json`, `ja.json`).
   - Keep `%s` and `%d` placeholders intact. Do not add HTML tags to translations (they are escaped automatically).
   - `tsfunnel` embeds every `tsfunnel/i18n/*.json` file at build time and selects the best match from the browser's `Accept-Language` header, falling back to English for any missing key.

3. **Website & install page (`docs/index.html`, `docs/install.html`)**
   - Copy `docs/i18n/en.json` to `docs/i18n/<lang>.json` using lowercase BCP 47 tags (for example `es.json`, `zh-cn.json`, `ja.json`).
   - Register the language in [`docs/i18n/languages.json`](docs/i18n/languages.json) with at least `code` and `label` (the language name in its own script, such as `"Español"` or `"日本語"`). Optional fields:
     - `"cjk": true` for CJK heading typography sizing.
     - `"dir": "rtl"` for right-to-left scripts (note: the stylesheet currently uses physical left/right rules, so RTL additions may also need CSS review).
     - `"demoTheme"`: `"default"` (WhatsApp / OpenTable / Uber Eats, inherited by default) or `"kr"` (KakaoTalk / CatchTable / Coupang Eats).
     - `"keyboard"` / `"price"` to customize the demo phone's virtual keyboard or checkout currency animation. If you change `"price"`, keep the currency amounts in the order demo strings (`fd_p1`, `fee`, `discount`, `subtotal`, `saved`, `gr_user`, `gr_a1`, `gr_a2`, etc.) consistent with it.
   - Keep named `{placeholder}` tokens (such as `{version}`, `{size}`, `{url}`, `{host}`, `{device}`, `{tailnet}`) intact. Do not add HTML tags — use `\n` for line breaks where needed.
   - The interactive tool simulator's mock Android Settings screen and sample tool outputs stay English by design (only the tool descriptions and page UI are localized).
   - The site selects a language from `?lang=`, saved preference, or `navigator.languages` (with `?og=1` defaulting to English unless `?lang=` is explicit), and falls back to English for missing keys or failed dictionary loads.
   - To preview website translations locally over HTTP (required because `fetch('i18n/...')` does not run over `file://`), run `python3 -m http.server 8000 -d docs` and open `http://localhost:8000/?lang=<lang>`.

4. **Keep protocol terms untranslated**
   - Keep product and protocol names such as `DroidPod`, `Tailscale`, `Funnel`, `MagicDNS`, `Tailnet`, `MCP`, `OAuth 2.0`, `PKCE S256`, `HMAC-SHA256`, `Let's Encrypt`, and prompt identifiers (`RFC 8628`, `urn:ietf:params:oauth:grant-type:device_code`, `phone:read`, `phone_status`) intact.

## Validating your translation

Run the translation check script from the repository root:

```bash
python3 scripts/check-i18n.py
```

Partial translations are welcome — any untranslated key automatically falls back to English. The validator checks XML/JSON syntax, unknown keys, format placeholders, HTML tag restrictions, `locales_config.xml` registration, and `docs/i18n/languages.json` entries.
