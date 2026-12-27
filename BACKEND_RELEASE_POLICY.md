# Skull Flow — Unified Client & Backend Release Policy

> Effective starting with **Skull Flow `2.3.5-alpha` (`versionCode = 65`)** for **all** future releases: Alpha, Beta, Release Candidate, and Stable (including hotfixes and small patches).

## 1. Core Principle

The **Android client** (`app/`) and the **Python backend** (`server/`) form a **single software system**.
Building an APK alone is **never** sufficient to declare a Skull Flow release complete.

A release MUST NEVER repeat the `2.3.5-alpha` drift where the Android client was at `2.3.5` while the production VPS remained at `1.9.3 Alpha` (`schemaVersion: 6`, missing `/v1/calls`, no HTTPS/WSS reverse proxy).

---

## 2. Mandatory 10-Step Release Checklist

For **every** release or patch:

1. **Impact analysis**: Check whether any Android change touches backend routes, auth/JWT claims, quotas, AI gateway, WebSocket/WSS events, voice calls, sync payloads, or DB schema.
2. **Backend update (when affected)**: Implement backend changes alongside Android changes in the same release cycle.
3. **API compatibility check**: Verify backward compatibility with the previous released Android client (additive DB migrations, non-breaking JSON defaults).
4. **Version parity**:
   - Bump `app/build.gradle.kts` (`versionName`, `versionCode`).
   - Bump `server/schoolflow_server.py` (`SERVER_VERSION`) when backend code changes — or explicitly record backend compatibility (`server version X verified compatible`) in the release report if the patch is strictly client-only.
5. **Automated tests**:
   - Backend: `python3 -B -m unittest discover -s server`
   - Android JVM: `./gradlew testStandardDebugUnitTest testDeveloperDebugUnitTest`
   - Android instrumented + Lint + R8.
6. **Database migration review**: Confirm migrations are additive, idempotent, tested against prior schema versions, and never drop user accounts, chats, settings, or history.
7. **VPS deployment (when backend changes or lags behind)**:
   - Run `./server/deploy/deploy_v19.sh` (creates DB dump + env backup + `prev_code.tar.gz` rollback snapshot, verifies SHA-256, runs health check & automatic rollback on failure).
   - Never modify or disrupt unrelated services/virtual hosts on the VPS (e.g., `other-service.example.com`).
8. **Live health & version verification**:
   - Confirm `GET https://<domain>/v1/health` returns `version == SERVER_VERSION`, expected `schemaVersion`, `databaseDialect: "postgresql"`, `websocketEnabled: true`, `voiceCallsEnabled: true` (when calls are enabled), and `providers.gemini.gatewayActive: true` (when AI is enabled).
   - Verify TLS certificate chain & expiry (`>= 7` days remaining), WSS upgrade over TLS, HTTP→HTTPS `308` redirect, and that internal ports `8787`/`8788` remain bound strictly to `127.0.0.1`.
   - Verify Developer backend (`https://dev-api.example.com`) matches or is explicitly documented.
9. **Client ↔ live server integration checks**:
   - Run `server/deploy/verify_live_v19.py` over HTTPS/WSS (`--expected-version`, `--min-schema`, `--require-https`).
   - When AI or calls changed: confirm a **real** Gemini response through the backend and **real** 2-device bidirectional WebRTC audio over TURN (not mocks).
10. **Final APK release & report**:
    - Only after steps 1–9 succeed (or any externally inaccessible step is explicitly marked **`BLOCKED`** with the exact reason and never claimed complete), publish version-labeled V2-signed APKs (`SkullFlow-<versionName>-v<versionCode>-<abi>-release.apk`) and `REPORT-<version>.md`.

---

## 3. Client-Only Patch Exception

If a patch genuinely does **not** alter backend code, routes, payloads, or schema:
- Do not needlessly rewrite or restart the backend.
- Still query live `/v1/health`, verify version/schema compatibility, and document the matched versions in the release report.

---

## 4. Security & Coexistence Rules

- **Secrets server-only**: Gemini API keys, TURN secrets, JWT signing secrets, and FCM credentials live exclusively in protected server `.env` / environment variables outside source control and never enter APKs, logs, prompts, or error responses.
- **No quota-bypass rotation**: The backend uses the configured active Gemini key slot and must never round-robin or rotate keys to bypass provider HTTP `429` limits.
- **Strict TLS**: Never disable TLS certificate verification or `requireHttps = true` for `/v1/calls` / WSS in production.
- **Rollback readiness**: Every deploy must retain `/var/backups/schoolflow/releases/<timestamp>/` containing `prev_code.tar.gz`, redacted/protected config backup (`chmod 600`), and DB dump. Use `./server/deploy/deploy_v19.sh --rollback <dir>` for immediate rollback.
- **VPS coexistence**: Keep School Flow in its own nginx virtual host (`server/deploy/nginx-schoolflow-https.conf`) and dedicated loopback upstream ports (`127.0.0.1:8787` / `127.0.0.1:8788`). Never alter other applications hosted on the same VPS (`other-service.example.com`, Telegram bots, etc.).
- **No fake PASS claims**: If SSH access, live credentials, DNS/TLS cert, `coturn`, or dual test devices are unavailable, report the exact check as **`BLOCKED`** and ask the owner for access/config rather than guessing or bypassing access controls.
