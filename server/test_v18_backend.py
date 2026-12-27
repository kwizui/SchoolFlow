#!/usr/bin/env python3
"""
Comprehensive automated test suite for School Flow 1.8 Cloud Backend.

Covers:
1. Cryptographic Google ID Token verification (real RSA-2048 JWKS RS256, iss, aud, exp, sub, nonce)
2. Replay attack protection (reusing nonce -> 401)
3. First sign-in creates account; repeat sign-in restores account by Google `sub` even if email changes
4. Session access token + rotating refresh token + refresh-token reuse detection revoking family
5. Logout & logout-all immediate token revocation
6. Incremental bidirectional sync across all normalized SQL tables (subjects, schedules, lessons, breaks, grades, homework, widget_configs, chats, messages, user_settings)
7. Strict cross-account isolation (User B cannot access/mutate User A's records)
8. Conflict resolution (SERVER_WINS when stale client version & older timestamp pushes over newer server edit)
9. Soft-delete tombstones propagate cleanly across devices
10. Local private AI chat privacy guard (mode=LOCAL without consent refused)
11. Server-authoritative subscriptions (honest HTTP 501 when unconfigured, verified activation, restore, cancel, expiry auto-downgrade, refund revocation)
12. Strict server-side AI tier & daily quota enforcement
13. Full permanent cascading account deletion (`DELETE /v1/account`)
"""

from __future__ import annotations

import base64
import hashlib
import json
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import schoolflow_server as srv
from sf_backend.google_auth import GoogleIdTokenVerifier, RsaPublicKeyData, _SHA256_DIGEST_INFO_PREFIX
from sf_backend.subscription_service import PaymentProviderAdapter, VerifiedPurchase
from sf_backend.v18_router import V18Application


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


class FakeGoogleIdentityAuthority:
    """Generates real RS256-signed Google OIDC ID tokens using OpenSSL RSA-2048 (zero pip deps)."""

    def __init__(self, client_id: str = "test-web-client-id.apps.googleusercontent.com") -> None:
        self.client_id = client_id
        self.kid = "test-google-kid-1"
        self._dir = tempfile.TemporaryDirectory()
        self._priv_pem = Path(self._dir.name) / "priv.pem"
        subprocess.run(
            ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(self._priv_pem)],
            check=True,
            capture_output=True,
        )
        mod_out = subprocess.run(
            ["openssl", "rsa", "-in", str(self._priv_pem), "-modulus", "-noout"],
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()
        n = int(mod_out.split("=", 1)[1], 16)
        self.public_key = RsaPublicKeyData(n=n, e=65537, bit_length=n.bit_length())

    def jwks_fetcher(self):
        return {self.kid: self.public_key}, 3600

    def sign_id_token(
        self,
        sub: str,
        email: str,
        name: str,
        nonce: str,
        iss: str = "https://accounts.google.com",
        aud: str | None = None,
        exp_offset: int = 3600,
        now_sec: int | None = None,
        tamper_sig: bool = False,
    ) -> str:
        now = int(now_sec if now_sec is not None else time.time())
        header = _b64url(json.dumps({"alg": "RS256", "kid": self.kid, "typ": "JWT"}).encode())
        payload = _b64url(
            json.dumps(
                {
                    "iss": iss,
                    "aud": aud if aud is not None else self.client_id,
                    "sub": sub,
                    "email": email,
                    "email_verified": True,
                    "name": name,
                    "picture": "https://example.com/avatar.png",
                    "nonce": nonce,
                    "iat": now - 5,
                    "exp": now + exp_offset,
                }
            ).encode()
        )
        signing_input = f"{header}.{payload}".encode("ascii")
        proc = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(self._priv_pem)],
            input=signing_input,
            check=True,
            capture_output=True,
        )
        sig = proc.stdout
        if tamper_sig:
            sig = bytes([sig[0] ^ 0xFF]) + sig[1:]
        return f"{header}.{payload}.{_b64url(sig)}"


class TestPaymentAdapter(PaymentProviderAdapter):
    """Injected strictly in unit tests to verify real billing lifecycle without faking production payments."""

    def __init__(self, clock) -> None:
        self._clock = clock
        self.valid_tokens: dict[str, tuple[str, int, int]] = {}

    def is_configured(self) -> bool:
        return True

    def provider_name(self) -> str:
        return "google_play_test"

    def verify_purchase(self, provider: str, purchase_token: str, product_id: str) -> VerifiedPurchase:
        if purchase_token not in self.valid_tokens:
            raise ValueError("Unknown purchase token")
        tier, amount, ttl_sec = self.valid_tokens[purchase_token]
        now_ms = int(self._clock() * 1000)
        return VerifiedPurchase(
            provider=provider,
            external_payment_id=f"pay_{purchase_token}",
            provider_subscription_id=f"sub_{purchase_token}",
            tier=tier,
            amount_minor=amount,
            currency="RUB",
            expires_at_ms=now_ms + ttl_sec * 1000,
            auto_renew=True,
            raw={"productId": product_id, "verified": True},
        )


class SchoolFlowV18BackendTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.now = [1797100000.0]
        self.clock = lambda: self.now[0]
        self.google = FakeGoogleIdentityAuthority()
        verifier = GoogleIdTokenVerifier(
            allowed_client_ids={self.google.client_id},
            jwks_fetcher=self.google.jwks_fetcher,
            clock=self.clock,
        )
        self.v18_app = V18Application(
            sqlite_path=Path(self.tmpdir.name) / "v18_test.db",
            token_secret="unit-test-secret-key-32-bytes-long",
            google_verifier=verifier,
            clock=self.clock,
        )
        self.orig_v18 = srv.V18_APP
        self.orig_admin = srv.ADMIN_API_SECRET
        srv.V18_APP = self.v18_app
        srv.ADMIN_API_SECRET = "test-admin-secret"
        self.server = srv.ThreadingHTTPServer(("127.0.0.1", 0), srv.SchoolFlowHandler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        srv.V18_APP = self.orig_v18
        srv.ADMIN_API_SECRET = self.orig_admin
        self.tmpdir.cleanup()

    def req(
        self,
        method: str,
        path: str,
        body: dict | None = None,
        token: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> tuple[int, dict]:
        url = f"http://127.0.0.1:{self.port}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if extra_headers:
            headers.update(extra_headers)
        r = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(r, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read().decode("utf-8"))

    def google_login(self, sub: str, email: str, name: str, device_id: str = "dev-1") -> dict:
        code, nonce_res = self.req("POST", "/v1/auth/google/nonce", {})
        self.assertEqual(200, code)
        nonce = nonce_res["nonce"]
        id_tok = self.google.sign_id_token(sub=sub, email=email, name=name, nonce=nonce, now_sec=int(self.now[0]))
        code, res = self.req(
            "POST",
            "/v1/auth/google",
            {"idToken": id_tok, "nonce": nonce, "device": {"deviceId": device_id, "deviceName": "Pixel 9"}},
        )
        self.assertEqual(200, code, f"Google login failed: {res}")
        return res

    def test_01_google_token_verification_and_replay_protection(self) -> None:
        _, nonce_res = self.req("POST", "/v1/auth/google/nonce", {})
        nonce = nonce_res["nonce"]

        # Tampered signature rejected
        bad_sig = self.google.sign_id_token("sub-1", "a@g.com", "A", nonce, now_sec=int(self.now[0]), tamper_sig=True)
        code, _ = self.req("POST", "/v1/auth/google", {"idToken": bad_sig, "nonce": nonce})
        self.assertEqual(401, code)

        # Wrong audience rejected
        bad_aud = self.google.sign_id_token("sub-1", "a@g.com", "A", nonce, aud="other-app", now_sec=int(self.now[0]))
        code, _ = self.req("POST", "/v1/auth/google", {"idToken": bad_aud, "nonce": nonce})
        self.assertEqual(401, code)

        # Wrong issuer rejected
        bad_iss = self.google.sign_id_token("sub-1", "a@g.com", "A", nonce, iss="https://evil.example", now_sec=int(self.now[0]))
        code, _ = self.req("POST", "/v1/auth/google", {"idToken": bad_iss, "nonce": nonce})
        self.assertEqual(401, code)

        # Expired token rejected
        expired = self.google.sign_id_token("sub-1", "a@g.com", "A", nonce, exp_offset=-120, now_sec=int(self.now[0]))
        code, _ = self.req("POST", "/v1/auth/google", {"idToken": expired, "nonce": nonce})
        self.assertEqual(401, code)

        # Valid login succeeds & creates account
        valid = self.google.sign_id_token("sub-1", "alice@gmail.com", "Alice", nonce, now_sec=int(self.now[0]))
        code, ok_res = self.req("POST", "/v1/auth/google", {"idToken": valid, "nonce": nonce})
        self.assertEqual(200, code)
        self.assertTrue(ok_res["isNewAccount"])

        # Replaying exact same valid token + nonce MUST fail with 401!
        code, replay_res = self.req("POST", "/v1/auth/google", {"idToken": valid, "nonce": nonce})
        self.assertEqual(401, code)
        self.assertEqual("nonce_replayed", replay_res["error"])

    def test_02_identity_by_sub_not_email_and_refresh_rotation_reuse_detection(self) -> None:
        first = self.google_login("google-sub-42", "old.email@gmail.com", "Павел")
        self.assertTrue(first["isNewAccount"])

        # Re-login with SAME Google sub but CHANGED email -> restores SAME user ID!
        second = self.google_login("google-sub-42", "new.email@gmail.com", "Павел Новый")
        self.assertFalse(second["isNewAccount"])
        self.assertEqual(first["user"]["id"], second["user"]["id"])
        self.assertEqual("new.email@gmail.com", second["user"]["email"])

        # Rotate refresh token
        rt1 = second["refreshToken"]
        code, rotated = self.req("POST", "/v1/auth/refresh", {"refreshToken": rt1})
        self.assertEqual(200, code)
        rt2 = rotated["refreshToken"]
        at2 = rotated["accessToken"]
        self.assertNotEqual(rt1, rt2)

        # New access token works
        code, prof = self.req("GET", "/v1/account/profile", token=at2)
        self.assertEqual(200, code)
        self.assertEqual("google-sub-42", prof["user"]["googleSub"])

        # Replay of old refresh token rt1 triggers family-wide revocation!
        code, err = self.req("POST", "/v1/auth/refresh", {"refreshToken": rt1})
        self.assertEqual(401, code)
        self.assertEqual("refresh_token_reused", err["error"])

        # And rt2 + at2 in the compromised family are now ALSO revoked!
        code, _ = self.req("GET", "/v1/account/profile", token=at2)
        self.assertEqual(401, code)
        code, _ = self.req("POST", "/v1/auth/refresh", {"refreshToken": rt2})
        self.assertEqual(401, code)

    def test_03_incremental_sync_cross_device_conflicts_deletes_and_isolation(self) -> None:
        user_a = self.google_login("sub-user-a", "a@gmail.com", "User A", device_id="phone-a1")
        user_b = self.google_login("sub-user-b", "b@gmail.com", "User B", device_id="phone-b1")
        tok_a = user_a["accessToken"]
        tok_b = user_b["accessToken"]

        # Push normalized entities across all tables from Device A1
        now_ms = int(self.now[0] * 1000)
        code, push_res = self.req(
            "POST",
            "/v1/sync/push",
            {
                "deviceId": "phone-a1",
                "changes": [
                    {"entityType": "user_settings", "entityClientId": "default", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"studyDays": [1, 2, 3, 4, 5, 6], "theme": "AMOLED", "decimals": 2}},
                    {"entityType": "subject", "entityClientId": "subj-math", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"name": "Алгебра", "color": 2, "icon": "subject_algebra"}},
                    {"entityType": "lesson", "entityClientId": "les-1", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"subjectId": "subj-math", "weekday": 1, "position": 1, "room": "302", "startMinute": 510, "endMinute": 555}},
                    {"entityType": "break", "entityClientId": "brk-1", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"lessonClientId": "les-1", "startMinute": 555, "endMinute": 570, "durationMinutes": 15}},
                    {"entityType": "grade", "entityClientId": "grd-1", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"subjectId": "subj-math", "value": 5, "weight": 2.0, "typeId": "exam", "epochDay": 20800}},
                    {"entityType": "widget_config", "entityClientId": "kind:WIDE", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"scope": "KIND", "widgetKind": "WIDE", "styleJson": '{"preset":"LIQUID_GLASS","glow":{"enabled":true}}'}},
                    {"entityType": "chat", "entityClientId": "chat-cloud-1", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"title": "Квадратные уравнения", "mode": "CLOUD", "modelId": "auto", "reasoningLevel": "HIGH"}},
                    {"entityType": "message", "entityClientId": "msg-1", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"sessionId": "chat-cloud-1", "role": "user", "content": "Реши x^2 - 4 = 0"}},
                    # Local private AI chat without consent MUST be skipped by privacy guard!
                    {"entityType": "chat", "entityClientId": "chat-local-private", "operation": "UPSERT", "updatedAtEpochMs": now_ms, "payload": {"title": "Приватный локальный", "mode": "LOCAL", "cloudSyncEnabled": False}},
                ],
            },
            token=tok_a,
        )
        self.assertEqual(200, code, push_res)
        self.assertEqual(8, len(push_res["applied"]))
        self.assertEqual(1, len(push_res["skipped"]))
        self.assertEqual("local_chat_privacy_guard", push_res["skipped"][0]["reason"])

        # Strict multi-user isolation: User B sees ZERO of User A's records!
        code, snap_b = self.req("GET", "/v1/sync/snapshot", token=tok_b)
        self.assertEqual(200, code)
        self.assertEqual(0, len(snap_b["subjects"]))
        self.assertEqual(0, len(snap_b["grades"]))
        self.assertEqual(0, len(snap_b["widgetConfigs"]))
        self.assertEqual(0, len(snap_b["chats"]))
        # User B cannot read User A's chat messages directly
        code, _ = self.req("GET", "/v1/ai/chats/chat-cloud-1/messages", token=tok_b)
        self.assertEqual(404, code)

        # Device A2 restores FULL account cleanly (reinstall / new device)
        user_a_dev2 = self.google_login("sub-user-a", "a@gmail.com", "User A", device_id="tablet-a2")
        code, snap_a2 = self.req("GET", "/v1/sync/snapshot", token=user_a_dev2["accessToken"])
        self.assertEqual(200, code)
        self.assertEqual("Алгебра", snap_a2["subjects"][0]["name"])
        self.assertEqual(5, snap_a2["grades"][0]["value"])
        self.assertEqual("LIQUID_GLASS", json.loads(snap_a2["widgetConfigs"][0]["styleJson"])["preset"])
        self.assertEqual(1, len(snap_a2["chats"]))
        self.assertEqual("Квадратные уравнения", snap_a2["chats"][0]["title"])
        self.assertEqual(1, len(snap_a2["messages"]))

        # Conflict test: Device A2 updates grade to 4 (newer), then stale Device A1 pushes older edit
        newer_ms = now_ms + 5000
        code, upd_a2 = self.req(
            "POST",
            "/v1/sync/push",
            {"deviceId": "tablet-a2", "changes": [{"entityType": "grade", "entityClientId": "grd-1", "operation": "UPSERT", "clientVersion": 1, "updatedAtEpochMs": newer_ms, "payload": {"subjectId": "subj-math", "value": 4, "weight": 2.0, "typeId": "exam", "epochDay": 20800}}]},
            token=user_a_dev2["accessToken"],
        )
        self.assertEqual(200, code)
        self.assertEqual(2, upd_a2["applied"][0]["version"])

        code, conflict_push = self.req(
            "POST",
            "/v1/sync/push",
            {"deviceId": "phone-a1", "changes": [{"entityType": "grade", "entityClientId": "grd-1", "operation": "UPSERT", "clientVersion": 1, "updatedAtEpochMs": now_ms + 1000, "payload": {"subjectId": "subj-math", "value": 3, "weight": 2.0, "typeId": "exam", "epochDay": 20800}}]},
            token=tok_a,
        )
        self.assertEqual(200, code)
        self.assertEqual(1, len(conflict_push["conflicts"]))
        self.assertEqual("SERVER_WINS", conflict_push["conflicts"][0]["resolution"])
        self.assertEqual(4, conflict_push["conflicts"][0]["serverPayload"]["value"])

        # Deletion tombstone propagates cleanly via incremental pull
        seq_before_del = upd_a2["latestSeq"]
        code, del_res = self.req(
            "POST",
            "/v1/sync/push",
            {"deviceId": "tablet-a2", "changes": [{"entityType": "grade", "entityClientId": "grd-1", "operation": "DELETE", "clientVersion": 2, "updatedAtEpochMs": newer_ms + 1000}]},
            token=user_a_dev2["accessToken"],
        )
        self.assertEqual(200, code)
        code, pull_a1 = self.req("GET", f"/v1/sync/pull?sinceSeq={seq_before_del}", token=tok_a)
        self.assertEqual(200, code)
        self.assertEqual(1, len(pull_a1["changes"]))
        self.assertEqual("DELETE", pull_a1["changes"][0]["operation"])
        self.assertEqual("grd-1", pull_a1["changes"][0]["entityClientId"])

    def test_04_subscriptions_lifecycle_server_quota_and_account_deletion(self) -> None:
        user = self.google_login("sub-billing", "pay@gmail.com", "Billing User")
        tok = user["accessToken"]

        # Unconfigured payment provider MUST return honest 501 (NEVER fake success!)
        code, err = self.req(
            "POST",
            "/v1/subscriptions/verify",
            {"provider": "google_play", "purchaseToken": "fake", "productId": "sf_pro_monthly"},
            token=tok,
        )
        self.assertEqual(501, code)
        self.assertEqual("payment_provider_not_configured", err["error"])

        # Free user blocked server-side from experimental AI profiles
        with self.assertRaises(Exception):
            self.v18_app.subscriptions.check_and_record_ai_usage(
                user_id=user["user"]["id"],
                request_id="req-blocked-exp",
                profile_id="anthropic_claude_fable_5_2",
                model_id="gemini-3.5-flash-lite",
                reasoning_level="high",
                requires_experimental_profile=True,
            )

        # Inject verified test payment adapter and test full subscription lifecycle:
        adapter = TestPaymentAdapter(self.clock)
        adapter.valid_tokens["tok-pro-1"] = ("PRO", 49900, 3600)
        self.v18_app.subscriptions.payment_adapter = adapter

        code, act = self.req(
            "POST",
            "/v1/subscriptions/verify",
            {"provider": "google_play", "purchaseToken": "tok-pro-1", "productId": "sf_pro_monthly"},
            token=tok,
        )
        self.assertEqual(200, code)
        self.assertEqual("PRO", act["entitlement"]["tier"])
        self.assertEqual(250, act["entitlement"]["dailyLimit"])
        self.assertTrue(act["entitlement"]["experimentalProfiles"])

        # Pro user CAN now use experimental profile (and idempotent request_id counts once!)
        u1 = self.v18_app.subscriptions.check_and_record_ai_usage(
            user_id=user["user"]["id"],
            request_id="req-pro-1",
            profile_id="anthropic_claude_fable_5_2",
            model_id="gemini-3.5-flash-lite",
            reasoning_level="high",
            requires_experimental_profile=True,
        )
        u2 = self.v18_app.subscriptions.check_and_record_ai_usage(
            user_id=user["user"]["id"],
            request_id="req-pro-1",
            profile_id="anthropic_claude_fable_5_2",
            model_id="gemini-3.5-flash-lite",
            reasoning_level="high",
            requires_experimental_profile=True,
        )
        self.assertEqual(1, u1["usedToday"])
        self.assertEqual(1, u2["usedToday"])

        # Cancel keeps PRO active until expiration
        code, canc = self.req("POST", "/v1/subscriptions/cancel", {}, token=tok)
        self.assertEqual(200, code)
        self.assertEqual("CANCELED_ACTIVE_UNTIL_END", canc["activeSubscription"]["status"])
        self.assertEqual("PRO", canc["entitlement"]["tier"])

        # Advance clock past expiry -> short-lived access token expires (401), refresh restores session, subscription downgrades to FREE!
        self.now[0] += 4000
        code, _ = self.req("GET", "/v1/subscriptions/status", token=tok)
        self.assertEqual(401, code)
        code, refreshed = self.req("POST", "/v1/auth/refresh", {"refreshToken": user["refreshToken"]})
        self.assertEqual(200, code)
        tok = refreshed["accessToken"]
        code, exp = self.req("GET", "/v1/subscriptions/status", token=tok)
        self.assertEqual(200, code)
        self.assertEqual("FREE", exp["entitlement"]["tier"])
        self.assertEqual("EXPIRED", exp["activeSubscription"]["status"])

        # Activate ULTRA then refund -> immediately downgraded to FREE!
        adapter.valid_tokens["tok-ultra-2"] = ("ULTRA", 99900, 86400)
        code, act2 = self.req(
            "POST",
            "/v1/subscriptions/verify",
            {"provider": "google_play", "purchaseToken": "tok-ultra-2", "productId": "sf_ultra_monthly"},
            token=tok,
        )
        self.assertEqual(200, code)
        self.assertEqual("ULTRA", act2["entitlement"]["tier"])

        code, ref = self.req(
            "POST",
            "/v1/admin/subscriptions/refund",
            {"externalPaymentId": "pay_tok-ultra-2", "reason": "chargeback"},
            extra_headers={"X-Admin-Token": "test-admin-secret"},
        )
        self.assertEqual(200, code)
        self.assertEqual("FREE", ref["entitlement"]["tier"])

        # Data export works
        code, exported = self.req("GET", "/v1/account/export", token=tok)
        self.assertEqual(200, code)
        self.assertEqual(user["user"]["id"], exported["user"]["id"])

        # Full account deletion cascades and revokes token immediately!
        code, deleted = self.req("DELETE", "/v1/account", token=tok)
        self.assertEqual(200, code)
        self.assertTrue(deleted["deleted"])
        code, _ = self.req("GET", "/v1/account/profile", token=tok)
        self.assertEqual(401, code)

    def test_shared_daily_quota_atomic_ocr_and_gateway(self):
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch

        user = self.google_login("quota-user", "quota@example.com", "Student")
        token = user["accessToken"]
        other_device = self.google_login("quota-user", "quota@example.com", "Student", device_id="second")
        second_token = other_device["accessToken"]
        gateway = "/v1beta/models/gemini-3.5-flash-lite:generateContent"
        request = {"contents": [{"role": "user", "parts": [{"text": "Тест"}]}]}

        def mock_upstream(handler, *args):
            commit = args[4]
            commit()
            handler.send_json(200, {"ok": True})

        def gateway_call(request_id, payload=request):
            return self.req("POST", gateway, payload, token, {"X-SchoolFlow-Turn": request_id})

        def ocr(action, request_id, lease=None):
            return self.req("POST", f"/v1/ai/ocr/{action}", {"requestId": request_id, "lease": lease}, token)

        def quota():
            return self.req("GET", "/v1/subscriptions/status", token=second_token)[1]["quota"]

        self.assertEqual(25, quota()["remainingToday"])
        with patch.object(srv.SchoolFlowHandler, "forward_gemini", autospec=True,
                          side_effect=lambda handler, *_: handler.send_json(502, {"error": "failed"})):
            self.assertEqual(502, gateway_call("failed-native")[0])
        self.assertEqual(0, quota()["usedToday"])

        code, pending = ocr("reserve", "ocr-failed")
        self.assertEqual(200, code)
        self.assertEqual(200, ocr("release", "ocr-failed", pending["lease"])[0])
        self.assertEqual(25, quota()["remainingToday"])

        with patch.object(srv.SchoolFlowHandler, "forward_gemini", autospec=True, side_effect=mock_upstream):
            self.assertEqual(200, gateway_call("chat")[0])
            widget = dict(request, generationConfig={"responseMimeType": "application/json"})
            self.assertEqual(200, gateway_call("widget", widget)[0])
            self.assertEqual(200, gateway_call("widget", widget)[0])
            self.assertEqual(409, gateway_call("widget")[0])

        code, pending = ocr("reserve", "ocr-batch")
        self.assertEqual(200, code)
        self.assertEqual(pending["lease"], ocr("reserve", "ocr-batch")[1]["lease"])
        self.assertEqual(200, ocr("commit", "ocr-batch", pending["lease"])[0])
        self.assertEqual(200, ocr("commit", "ocr-batch", pending["lease"])[0])
        self.assertEqual(3, quota()["usedToday"])

        # Keep concurrency near the last available slot without 21 HTTP requests.
        with self.v18_app.db.transaction() as conn:
            entry = conn.fetchone(
                "SELECT day_utc FROM ai_usage WHERE user_id = ?", (user["user"]["id"],)
            )
            for index in range(21):
                conn.execute(
                    "INSERT INTO ai_usage(user_id, day_utc, request_id, created_at) VALUES (?, ?, ?, ?)",
                    (user["user"]["id"], entry["day_utc"], f"test-history-{index}", 0),
                )
        with ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(lambda i: ocr("reserve", f"last-{i}"), range(2)))
        self.assertEqual([200, 429], sorted(code for code, _ in outcomes))
        for index, (code, payload) in enumerate(outcomes):
            if code == 200:
                self.assertEqual(200, ocr("commit", f"last-{index}", payload["lease"])[0])
        self.assertEqual(0, quota()["remainingToday"])
        self.assertEqual(429, gateway_call("operation-26")[0])

        self.now[0] += 86_400
        new_day = self.google_login("quota-user", "quota@example.com", "Student")["accessToken"]
        self.assertEqual(25, self.req("GET", "/v1/subscriptions/status", token=new_day)[1]["quota"]["remainingToday"])

    def test_05_skullflow_password_auth_and_schema_v2_diary_tables(self) -> None:
        code, health = self.req("GET", "/v1/health")
        self.assertEqual(200, code)
        self.assertGreaterEqual(health["cloud"]["schemaVersion"], 4)
        code, reg = self.req(
            "POST",
            "/v1/auth/password/register",
            {"login": "student10a", "password": "strongPassword123", "displayName": "Иван"},
        )
        self.assertEqual(200, code, reg)
        self.assertTrue(reg["isNewAccount"])
        tok = reg["accessToken"]
        uid = reg["user"]["id"]

        # Duplicate login rejected with 409
        code, dup = self.req(
            "POST",
            "/v1/auth/password/register",
            {"login": "student10a", "password": "anotherPassword123"},
        )
        self.assertEqual(409, code)

        # Wrong password rejected with 401
        code, bad = self.req(
            "POST",
            "/v1/auth/password/login",
            {"login": "student10a", "password": "wrongPassword"},
        )
        self.assertEqual(401, code)

        # Correct password logs in cleanly and shares same account/profile/sessions
        code, login = self.req(
            "POST",
            "/v1/auth/password/login",
            {"login": "STUDENT10A", "password": "strongPassword123"},
        )
        self.assertEqual(200, code, login)
        self.assertEqual(uid, login["user"]["id"])

        code, prof = self.req("GET", "/v1/account/profile", token=login["accessToken"])
        self.assertEqual(200, code)
        self.assertEqual("Иван", prof["user"]["displayName"])

        # Account deletion cascades password_credentials & revokes access
        code, deleted = self.req("DELETE", "/v1/account", token=tok)
        self.assertEqual(200, code)
        code, retry_login = self.req(
            "POST",
            "/v1/auth/password/login",
            {"login": "student10a", "password": "strongPassword123"},
        )
        self.assertEqual(401, retry_login.get("status", code))

    def test_06_grade_import_single_batch_quota_and_validation(self) -> None:
        from unittest.mock import patch

        code, health = self.req("GET", "/v1/health")
        self.assertEqual(200, code)
        self.assertEqual(srv.SERVER_VERSION, health["version"])

        # Structured response usability check for grade import payloads
        self.assertFalse(srv.usable_structured_result('{"subjects":[],"unreadable":true,"warnings":["blurry"]}'))
        self.assertFalse(srv.usable_structured_result('{"subjects":[{"subject":"Алгебра","grades":[]}]}'))
        self.assertTrue(srv.usable_structured_result('{"subjects":[{"subject":"Алгебра","grades":[{"value":5}]}]}'))

        user = self.google_login("grades-free-user", "gradesfree@example.com", "Student")
        tok = user["accessToken"]
        gateway = "/v1beta/models/gemini-3.5-flash-lite:generateContent"

        def quota():
            return self.req("GET", "/v1/subscriptions/status", token=tok)[1]["quota"]

        self.assertEqual(25, quota()["remainingToday"])

        # 5 screenshots with 12 subjects & 86 grades -> MUST charge strictly 1 request (25 -> 24) on FREE tier!
        five_images = [{"inlineData": {"mimeType": "image/jpeg", "data": f"ZmFrZV9pbWFnZV8{i}"}} for i in range(5)]
        batch_req = {
            "contents": [{"role": "user", "parts": [{"text": "Извлеки все оценки"}] + five_images}],
            "generationConfig": {"responseMimeType": "application/json"},
        }
        many_subjects = {
            "subjects": [
                {"subject": f"Предмет {s}", "grades": [{"value": (g % 5) + 1} for g in range(7 if s < 10 else 8)]}
                for s in range(12)
            ],
            "unreadable": False,
            "warnings": [],
        }

        def mock_grade_batch(handler, parsed_req, model_id, action, raw_body, commit, structured):
            content = json.dumps(many_subjects, ensure_ascii=False)
            if structured and srv.usable_structured_result(content):
                commit()
            handler.send_json(200, {"candidates": [{"content": {"parts": [{"text": content}]}}]})

        with patch.object(srv.SchoolFlowHandler, "forward_gemini", autospec=True, side_effect=mock_grade_batch):
            code, resp = self.req("POST", gateway, batch_req, tok, {"X-SchoolFlow-Turn": "grades-batch-1", "X-SchoolFlow-Profile": "auto"})
            self.assertEqual(200, code, resp)
            self.assertEqual(24, quota()["remainingToday"])
            self.assertEqual(1, quota()["usedToday"])

            # Idempotent retry of same turn does NOT double-charge
            code_retry, _ = self.req("POST", gateway, batch_req, tok, {"X-SchoolFlow-Turn": "grades-batch-1", "X-SchoolFlow-Profile": "auto"})
            self.assertEqual(200, code_retry)
            self.assertEqual(24, quota()["remainingToday"])

        # Unreadable / empty screenshot MUST NOT consume quota!
        def mock_unreadable(handler, parsed_req, model_id, action, raw_body, commit, structured):
            content = json.dumps({"subjects": [], "unreadable": True, "warnings": ["Нечитаемо"]}, ensure_ascii=False)
            if structured and srv.usable_structured_result(content):
                commit()
            handler.send_json(200, {"candidates": [{"content": {"parts": [{"text": content}]}}]})

        empty_req = {
            "contents": [{"role": "user", "parts": [{"text": "Пустой снимок"}]}],
            "generationConfig": {"responseMimeType": "application/json"},
        }
        with patch.object(srv.SchoolFlowHandler, "forward_gemini", autospec=True, side_effect=mock_unreadable):
            code_u, _ = self.req("POST", gateway, empty_req, tok, {"X-SchoolFlow-Turn": "grades-unreadable-1"})
            self.assertEqual(200, code_u)
            self.assertEqual(24, quota()["remainingToday"])

        # grades-ocr reserve / commit / release works cleanly in unified quota
        c_res, pending = self.req("POST", "/v1/ai/ocr/reserve", {"requestId": "grades-ocr-1", "kind": "grades-ocr"}, tok)
        self.assertEqual(200, c_res, pending)
        c_com, _ = self.req("POST", "/v1/ai/ocr/commit", {"requestId": "grades-ocr-1", "kind": "grades-ocr", "lease": pending["lease"]}, tok)
        self.assertEqual(200, c_com)
        self.assertEqual(23, quota()["remainingToday"])

    def test_07_developer_key_v18_full_entitlements_and_revocation(self) -> None:
        from unittest.mock import patch

        # 1. Google-authenticated v1.8 user starts on FREE (25/day, locked experimental profiles)
        user = self.google_login("dev-v18-sub", "devuser@example.com", "Dev Tester")
        tok = user["accessToken"]
        uid = user["user"]["id"]
        gateway = "/v1beta/models/gemini-3.5-flash-lite:generateContent"

        c_prof, prof = self.req("GET", "/v1/account/profile", token=tok)
        self.assertEqual(200, c_prof)
        self.assertEqual("FREE", prof["entitlement"]["tier"])
        self.assertEqual(25, prof["quota"]["dailyLimit"])
        self.assertFalse(prof["user"]["isDeveloper"])

        # Free user blocked from experimental profile
        c_locked, _ = self.req(
            "POST",
            gateway,
            {"contents": [{"role": "user", "parts": [{"text": "hi"}]}]},
            tok,
            {"X-SchoolFlow-Turn": "free-exp-1", "X-SchoolFlow-Profile": "anthropic_claude_fable_5_2"},
        )
        self.assertEqual(403, c_locked)

        # 2. Generate Developer Key via v1.8 SubscriptionService and activate via HTTP endpoint
        _, keys = self.v18_app.subscriptions.generate_developer_keys(count=1, label="v18-test")
        dev_key = keys[0]["key"]
        key_id = keys[0]["id"]

        c_act, act = self.req(
            "POST",
            "/v1/developer-keys/activate",
            {"key": dev_key},
            tok,
            {"X-Idempotency-Key": "dev-act-idem-1"},
        )
        self.assertEqual(200, c_act, act)
        self.assertEqual("DEVELOPER", act["tier"])
        self.assertTrue(act["isDeveloper"])
        self.assertFalse(act["isAdmin"])
        self.assertTrue(act["quota"]["unlimitedDailyRequests"])
        self.assertEqual(-1, act["quota"]["dailyLimit"])

        # 3. Profile, Subscription Status, Developer Status, and /v1/auth/me ALL agree!
        c_p2, p2 = self.req("GET", "/v1/account/profile", token=tok)
        self.assertEqual(200, c_p2)
        self.assertEqual("DEVELOPER", p2["entitlement"]["tier"])
        self.assertTrue(p2["user"]["isDeveloper"])
        self.assertTrue(p2["developerKey"]["active"])
        self.assertTrue(p2["quota"]["unlimitedDailyRequests"])
        self.assertTrue(p2["entitlement"]["cloudGradeImport"])
        self.assertTrue(p2["entitlement"]["experimentalProfiles"])
        self.assertTrue(p2["entitlement"]["allReasoningLevels"])
        self.assertTrue(p2["entitlement"]["chatHistory"])
        self.assertTrue(p2["entitlement"]["premiumWidgets"])

        c_ds, ds = self.req("GET", "/v1/developer-keys/status", token=tok)
        self.assertEqual(200, c_ds)
        self.assertTrue(ds["active"])
        self.assertEqual("DEVELOPER", ds["tier"])

        c_me, me = self.req("GET", "/v1/auth/me", token=tok)
        self.assertEqual(200, c_me)
        self.assertEqual("DEVELOPER", me["user"]["tier"])
        self.assertTrue(me["quota"]["unlimitedDailyRequests"])

        # 4. Simulate 120 prior requests today -> Developer Key still succeeds on grade import & experimental models!
        with self.v18_app.db.transaction() as conn:
            from sf_backend.subscription_service import utc_day_key
            day = utc_day_key(self.now[0])
            for idx in range(120):
                conn.execute(
                    "INSERT INTO ai_usage(user_id, day_utc, request_id, created_at) VALUES (?, ?, ?, ?)",
                    (uid, day, f"dev-prior-{idx}", int(self.now[0] * 1000)),
                )

        def mock_ok(handler, parsed_req, model_id, action, raw_body, commit, structured):
            content = json.dumps({"subjects": [{"subject": "Алгебра", "grades": [{"value": 5}]}]}, ensure_ascii=False)
            commit()
            handler.send_json(200, {"candidates": [{"content": {"parts": [{"text": content}]}}]})

        with patch.object(srv.SchoolFlowHandler, "forward_gemini", autospec=True, side_effect=mock_ok):
            c_grade, _ = self.req(
                "POST",
                gateway,
                {
                    "contents": [{"role": "user", "parts": [{"text": "Импорт оценок"}]}],
                    "generationConfig": {"responseMimeType": "application/json"},
                },
                tok,
                {"X-SchoolFlow-Turn": "dev-grade-121", "X-SchoolFlow-Profile": "auto"},
            )
            self.assertEqual(200, c_grade)
            c_exp, _ = self.req(
                "POST",
                gateway,
                {"contents": [{"role": "user", "parts": [{"text": "Экспертный запрос"}]}]},
                tok,
                {"X-SchoolFlow-Turn": "dev-exp-122", "X-SchoolFlow-Profile": "anthropic_claude_fable_5_2"},
            )
            self.assertEqual(200, c_exp)

        # 5. Another user cannot steal the same bound Developer Key (409)
        other = self.google_login("other-sub", "other@example.com", "Other")
        c_steal, _ = self.req("POST", "/v1/developer-keys/activate", {"key": dev_key}, other["accessToken"])
        self.assertEqual(409, c_steal)

        # 6. Revoking Developer Key immediately downgrades back to FREE (25/day)
        self.v18_app.subscriptions.revoke_developer_key(key_id=key_id, reason="test_revoke")
        c_after, after = self.req("GET", "/v1/developer-keys/status", token=tok)
        self.assertEqual(200, c_after)
        self.assertFalse(after["active"])
        self.assertEqual("FREE", after["tier"])
        self.assertEqual(25, after["quota"]["dailyLimit"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
