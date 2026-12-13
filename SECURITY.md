# Security Policy

DroidPod lets whoever holds a token operate a real phone, so security reports are taken seriously.

## Supported versions

| Version | Supported |
| --- | --- |
| >= 0.6.0 | Yes |
| 0.5.0 | No. It is missing security fixes; upgrade to the [latest release](https://github.com/HyunSeob/droidpod/releases/latest). |

## Reporting a vulnerability

Do not open a public issue for a vulnerability. Open a
[private security advisory](https://github.com/HyunSeob/droidpod/security/advisories/new) on GitHub instead.

Please include:

- The DroidPod version (shown in the app, or `serverInfo.version` from the MCP server).
- The Android version and device model.
- The network mode (Public Funnel or Tailnet only), if it matters.
- Steps to reproduce the problem.
- The impact: what an attacker can read, do or bypass, and what access they need first.

Before you attach logs, screenshots or requests, remove pairing codes, OAuth access and refresh tokens,
tailnet hostnames, webhook URLs and signing secrets, and private notification content.

## Security model

[docs/security.md](docs/security.md) describes what protects the endpoint: OAuth 2.0 with PKCE S256 or
Device Flow, the pairing code, scopes, Pause and Revoke All, the sealed loopback control plane, the
Sensitive App Guard and how the notification webhook is restricted.
