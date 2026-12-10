# DroidPod Design System

## Direction

Intuition-first utility standard (`Canon`, `seed:bf36e12a00100b16`) benchmarked against Tailscale, Cloudflare WARP, and Bitwarden. Designed for a set-and-forget headless Android phone appliance: immediate 0.5-second glanceability, zero decorative metaphor, progressive first-run setup that gets out of the way once live, and token-for-token visual continuity between the Android app (`MainActivity.java`) and browser OAuth consent page (`tsfunnel/authorize.go`).

## Color Tokens

| Role | Token | Hex | Usage |
| --- | --- | --- | --- |
| Ground | `bg` | `#141619` | Root activity window, OAuth page body, input field interiors |
| Surface | `surface` | `#1C2026` | Primary cards (`Connect`, `Access & Protection`, `Network`, `Notification webhook`, OAuth card) |
| Surface Alt | `surfaceAlt` | `#1E2227` | Top segmented tab track (`Home \| Settings`) |
| Stroke | `stroke` | `#2A3038` | `1dp` / `1px` card borders and hairline dividers |
| Control Fill | `button` | `#262C34` | Secondary buttons (`Pause`, `Save`, `Send Test`, `Open App Info`) |
| Control Stroke | `buttonStroke` | `#353D47` | Secondary button and text input borders |
| Text Primary | `text` | `#F1F3F5` | Headings, pairing code, active values |
| Text Secondary | `textDim` | `#9AA4B0` | Body copy, descriptions, field labels (≥6.4:1 on `#1C2026`) |
| Text Hint | `hint` | `#8B96A3` | Input hints, footer caption (≥4.5:1 WCAG AA on `#1C2026`) |
| Primary Action | `greenPrimary` | `#1F7A31` | Primary setup CTAs, active `Public Funnel` / `Tailnet Only` toggle, OAuth `Approve and connect` (`#196829` hover) |
| Live Accent | `green` / `greenText` | `#3FB950` / `#56D364` | Live status indicator dot, live banner title, OAuth input focus ring, switch thumb |
| Live Surface | `greenSurface` / `greenStroke` | `#16281E` / `#274835` | Tinted `Live` hero status banner |
| Caution / Paused | `amberText` / `amberSurface` / `amberStroke` | `#F0B072` / `#292014` / `#543D1D` | `Paused` banner, Android 13+ restricted-settings guide, OAuth inline error alert |
| Inline Link | `blue` | `#6CB6FF` | Inline card actions (`Copy`, `New`, `Share`) |
| Destructive | `red` | `#F87171` | `Revoke All` button label |

## Typography

- **UI Sans:** System sans (`Roboto` on Android, system sans stack on OAuth web) with `sans-serif-medium` for headings, tabs, buttons, and row titles.
- **Data / Monospace:** System monospace (`Typeface.MONOSPACE` on Android, `ui-monospace` stack with `font-variant-numeric: tabular-nums` on OAuth web) reserved strictly for the 6-digit pairing code, MCP URL, hostname/webhook inputs, and OAuth metadata values.
- **Scale:** App title `20sp`, section headings `16–18sp`, primary status `16sp`, body/controls `13–14sp`, helper captions `12sp`, pairing code `32sp` bold (`26px` on OAuth input).

## Layout, Spacing & Native Ergonomics

- **Information Architecture:**
  - **First-Run Setup (`activeTab == HOME` before initial 5/5):** Shows completed steps as compact single-line checks and expands only the single active blocking step (surfacing the Android 13+ Restricted Settings card directly above Accessibility / Notification Access). Automatically transitions to **Home** at 5/5.
  - **Home:** Top bar (`DroidPod` icon + `Home | Settings` switch) → full-width tinted status banner with `Pause` / `Resume` → inline warning banner (only when a permission drops) → `Connect` card (Pairing code + MCP URL) → `Access & Protection` card (`Revoke All` + `Protect sensitive apps`). Fits cleanly above the fold with zero scroll on standard phone heights.
  - **Settings:** `Network` (`Public Funnel` / `Tailnet Only` + hostname) → `Notification webhook` → collapsible `System checks` (`5/5 ready · Show/Hide`) → version/security footer.
- **Android Platform Guarantees:** Edge-to-edge `WindowInsets` (status bar, cutout, gesture bar, IME keyboard reveal), `600dp` centered `maxWidth` container for tablets and landscape viewports, aligned `16dp` vertical rail across Setup steps, multi-stage Let's Encrypt certificate provisioning progress indicator with elapsed seconds, `OnBackInvokedCallback` (API 33+) + `onBackPressed` fallback returning from `Settings` to `Home`, `44–48dp` touch targets, and `sp` scaling verified at `font_scale=1.3`.
- **GitHub Pages Landing (`docs/index.html`):** Zero-dependency static single-page landing with English default + Korean toggle (`EN | 한국어`). Muse-first hero: a dual-device stage pairing the agent's own chat UI (`Muse` / `Dots` / `Grok Bot`, official logos) with a `9:19.5` Android handset across three scenes (reply, use apps, forward alerts). Below the hero every section leads with a UI specimen and one-line copy: agent → direct encrypted tunnel → phone flow with `Public Funnel` / `Tailnet Only` toggle cards, a numbered screen-to-tree lens with the 13 tools grouped as `Screen` / `Input` / `Apps` / `Notifications` chips, security specimens (pairing code, Sensitive App Guard switch, `protected_ui`, `Pause` / `Revoke All`), and a four-step quick start beside a tabbed one-click-copy prompt block (install prompt, Claude Code CLI, first prompt). `1280×640` OG preview at `docs/assets/og-card.png`.

## Brand & Iconography

- **Master App Icon:** Satin-3D matte emerald Android dome head with dark circular eyes seated directly above a brushed off-white server deck bar (emerald LED left, dual recessed slots right) on deep charcoal (`#161A1E`), cropped to maximize legibility at `48dp` while clearing Circle and Squircle adaptive masks.
- **Assets:**
  - Adaptive Icon: `android-app/res/mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml` (`ic_launcher_background.xml` + `mipmap-*/ic_launcher_foreground.png` + Android 13+ `ic_launcher_monochrome.xml`).
  - Legacy Launcher Icons: `android-app/res/mipmap-*/ic_launcher.png` & `ic_launcher_round.png`.
  - Ongoing Notification Status Icon: `android-app/res/drawable/ic_stat_droidpod.xml` (`24dp` monochrome vector).
  - Browser OAuth Mark: Self-contained inline SVG in `tsfunnel/authorize.go` (`consentBrandMark`).
  - README Mark: `docs/assets/droidpod-icon.png` (`512×512`).

## Security UI Invariants

- Pairing code `TextView` retains `IMPORTANT_FOR_ACCESSIBILITY_NO` in addition to `PhoneAccessibilityService.ownSafe` redaction.
- `setRecentsScreenshotEnabled(false)` remains active on API 33+.
- Webhook URL (`TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`) and Signing Secret (`TYPE_TEXT_VARIATION_PASSWORD`) retain password-type masking and redaction.
