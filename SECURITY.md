# Security policy

## Reporting a vulnerability

Please **do not** open a public issue for security problems. Use GitHub's
[private vulnerability reporting](https://github.com/ErsatzHitman/opentalk/security/advisories/new) instead, with steps
to reproduce and the OpenTalk version (Settings → About). You'll get an answer as soon as possible; fixes ship as a new
release.

## What OpenTalk protects

- **API keys** are encrypted in `secrets.json` in OpenTalk's data folder, never logged, and sent only to the provider
  they belong to, over HTTPS. On Windows the encryption is DPAPI (current user); on macOS it is XChaCha20-Poly1305 with a
  random key that is stored in your login keychain; on Linux the same, with the key in the desktop's keyring (Secret Service),
  or, where there is none, in a file beside it that only your user can read.
- **Audio** is never written to disk and is sent only to the speech-to-text provider you configured.
- **The clipboard** used for pasting is restored afterwards. On Windows it is excluded from clipboard history; on macOS
  it is marked as transient (nspasteboard.org), which clipboard managers can ignore.
- **macOS permissions:** the control permission (*Accessibility*, or its new names on macOS 27) lets OpenTalk see key
  presses to find your hotkey, and press Command + V. Keys are matched in memory and never stored, logged or sent.
- There is no telemetry and no update check: OpenTalk only contacts the providers you configure.

## Downloads

All packages are built from this repository by GitHub Actions, and each release lists their SHA-256. None has a certificate
that Windows or Apple trusts yet, so both systems warn on the first start.

## For contributors

Never commit real API keys. Tests that call a live provider read the key from the environment
(`OPENTALK_SECRET_<PROVIDER>`, for example `OPENTALK_SECRET_OPENROUTER`); `.env`, `*.key` and `*.secret` are git-ignored.
