---
version: 1
slug: "rc-me-hyunseob-droidpod-mainactivity-java-a748bff8"
primary_target: "android-app/src/me/hyunseob/droidpod/MainActivity.java"
related_targets: ["tsfunnel/authorize.go"]
---

# Surface Brief: DroidPod Android App & OAuth Consent

- **Mode:** Operate
- **Audience:** Developers running a stock Android phone as a set-and-forget headless remote MCP appliance.
- **Job:** Survive first-run setup (Android 13+ restricted settings, 4 permissions, Tailscale login/Funnel) once; on rare return visits, verify live health, read the 6-digit pairing code and MCP URL, or hit Pause / Revoke All in one glance.
- **Constraints:** Zero-Gradle pure Android SDK (`aapt2`/`javac`/`d8`), English-only, inline HTML in `tsfunnel/authorize.go`, strict security invariants (`IMPORTANT_FOR_ACCESSIBILITY_NO`, `ownSafe`, `protected_ui`, password-masked webhook fields, `setRecentsScreenshotEnabled(false)`).

## Direction contract

THESIS: An intuition-first utility appliance built to the craft bar of Tailscale, Cloudflare WARP, and Bitwarden—refusing decorative metaphors and eliminating the single-scroll wall of 5 cards by isolating first-run setup and rarely touched settings from the live home screen.
OWN-WORLD: Deep neutral graphite ground (`#141619`), crisp tonal cards (`#1C2026`, `1dp` border `#2A3038`), calibrated Android emerald (`#238636` / `#3FB950`) for live state and primary setup CTAs, warm amber (`#D29922`) for paused/setup hold, soft blue (`#6CB6FF`) for inline copy/share actions, paired with the satin-3D Android-dome-over-white-server-deck brand icon (`NB-1`, enlarged for 48dp clarity).
STORY: First-time users immediately see only the single blocking setup step (with Android 13+ restricted settings surfaced right where needed); once 5/5 complete, the app opens directly onto Home showing live status, pairing code, MCP URL, connected clients, and Sensitive App Guard—matching the browser OAuth consent page token-for-token.
FIRST VIEWPORT: Top bar with DroidPod mark and `Home | Settings` segmented switch; full-width tinted status banner (`Live · Public Funnel` + `Pause` button); elevated Connect card displaying the large tabular 6-digit pairing code with `Copy`/`New` and MCP URL with `Copy`/`Share`; compact Access & Protection card below with `Revoke All` and the `Protect sensitive apps` switch.
FORM: Canon (category standard, safer register), `seed:bf36e12a00100b16`.
FINISH: unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance.
