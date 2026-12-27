# AGENTS.md — Skull Flow Repository Rules

These rules apply permanently to every AI agent working on **Skull Flow** (`app/` + `server/`).

## 1. Unified Client + Backend Releases (Mandatory)
Read and follow [`BACKEND_RELEASE_POLICY.md`](BACKEND_RELEASE_POLICY.md) for **every** release or patch (Alpha, Beta, RC, Stable):
- Treat Android (`app/`) and Python backend (`server/`) as one system.
- Always analyze backend impact, verify API compatibility, update `SERVER_VERSION` when backend code changes, run `python3 -B -m unittest discover -s server`, deploy via `server/deploy/deploy_v19.sh`, and verify live `/v1/health` (version, PostgreSQL schema, `gatewayActive`, `voiceCallsEnabled`, HTTPS, WSS, TLS cert expiry, TURN) + `server/deploy/verify_live_v19.py` before calling a release complete.
- Never allow version drift like Android `2.3.5` talking to VPS `1.9.3 Alpha`.
- An APK build alone does **not** complete a release that depends on backend changes.

## 2. Deployment, Safety & VPS Coexistence
- Reuse and improve `server/deploy/deploy_v19.sh` and `server/deploy/verify_live_v19.py` instead of creating duplicate deploy scripts.
- Back up database, code (`prev_code.tar.gz`), and config before every VPS deploy, and ensure automatic rollback on failed health/verification checks.
- **Never** modify, stop, or break unrelated projects on the shared VPS (including `other-service.example.com` / automotive Telegram bot).
- **Never** bypass SSH authentication, access controls, CAPTCHAs, or TLS certificate verification (`requireHttps = true` stays enabled on `/v1/calls`).

## 3. AI & Secrets Hygiene
- Never embed secret API keys (Gemini, OAuth secrets, TURN secrets, FCM service keys) in APKs, source code, git, or logs.
- Route Gemini API calls strictly through the existing Python backend with authenticated School Flow sessions.
- Never rotate Gemini API keys to bypass HTTP `429` or provider quotas.

## 4. APK Naming & Verification Honesty
- Always include `versionName` and `versionCode` in every staged APK filename (`SkullFlow-<versionName>-v<versionCode>-<abi>-release.apk` under `qa/<short-version>/`) and verify APK Signature Scheme **v2**, SHA-256, `aapt2 dump badging`, and Release smoke test.
- Never weaken or remove existing tests to force a pass.
- Mock/local tests do **not** prove live МЭШ, live Gemini API, live VPS deployment, or live two-device audio calls. Always report externally blocked checks explicitly as **`BLOCKED`** with the exact missing prerequisite.
