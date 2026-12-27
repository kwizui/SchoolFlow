#!/usr/bin/env python3
"""Integration & unit tests for School Flow 1.7.4 Alpha backend server."""

from __future__ import annotations

import io
import json
import os
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

os.environ["SCHOOLFLOW_QUIET_LOGS"] = "1"
os.environ["ALLOW_MOCK_PROVIDER"] = "true"
os.environ["DEV_SIMULATION_SECRET"] = "test-dev-secret"
os.environ["SCHOOLFLOW_ADMIN_SECRET"] = "test-admin-secret"

import schoolflow_server as srv
from admin_promos import create_batch


class _FakeHttpResponse:
    def __init__(self, payload: dict):
        self._raw = json.dumps(payload).encode("utf-8")

    def read(self) -> bytes:
        return self._raw

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


class SchoolFlowServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory()
        cls.db_path = Path(cls.tmp.name) / "test.db"
        cls.promo_file = Path(cls.tmp.name) / "promos.txt"
        srv.CONN = srv.init_db(cls.db_path)
        srv.ALLOW_MOCK_PROVIDER = True
        srv.DEV_SIMULATION_SECRET = "test-dev-secret"
        srv.ADMIN_API_SECRET = "test-admin-secret"
        cls.promos = create_batch(20, "LIFETIME", cls.db_path, cls.promo_file)
        cls.httpd = srv.run_server("127.0.0.1", 0)
        cls.port = cls.httpd.server_address[1]
        cls.base = f"http://127.0.0.1:{cls.port}"
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.httpd.shutdown()
        cls.httpd.server_close()
        srv.CONN.close()
        cls.tmp.cleanup()

    def request(self, method: str, path: str, body: dict | None = None, headers: dict | None = None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req_headers = {"Content-Type": "application/json"}
        if headers:
            req_headers.update(headers)
        req = urllib.request.Request(f"{self.base}{path}", data=data, headers=req_headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                raw = r.read().decode("utf-8")
                if r.headers.get("Content-Type", "").startswith("text/event-stream"):
                    return r.status, raw
                return r.status, json.loads(raw)
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8")
            return e.code, json.loads(raw)

    def test_auth_quota_idempotency_and_lifetime_tester_unlimited(self) -> None:
        # 1. Health & branding
        code, health = self.request("GET", "/v1/health")
        self.assertEqual(code, 200)
        self.assertEqual(health["status"], "ok")
        self.assertEqual(health["app"], "School Flow")
        self.assertEqual(health["version"], srv.SERVER_VERSION)

        # 2. Register free user
        code, reg = self.request(
            "POST",
            "/v1/auth/register",
            {"email": "student@example.com", "password": "secret123", "displayName": "Иван"},
        )
        self.assertEqual(code, 201)
        token = reg["token"]
        self.assertEqual(reg["user"]["tier"], "FREE")
        self.assertEqual(reg["quota"]["dailyLimit"], 25)
        self.assertEqual(reg["quota"]["remainingToday"], 25)
        self.assertFalse(reg["quota"]["unlimitedDailyRequests"])
        auth = {"Authorization": f"Bearer {token}"}

        # Free has both import features. Bad input reaches validation without invoking the provider.
        self.assertTrue(reg["quota"]["cloudScheduleImport"])
        self.assertTrue(reg["quota"]["cloudHomeworkImport"])
        code, err = self.request("POST", "/v1/ai/import/schedule", {"images": []}, auth)
        self.assertEqual(code, 400)
        self.assertEqual(err["error"], "invalid_images")

        # Experimental profiles still require the appropriate entitlement.

        code, err = self.request(
            "POST",
            "/v1/ai/chat",
            {
                "profileId": "anthropic_claude_fable_5_2",
                "provider": "mock",
                "messages": [{"role": "user", "content": "Привет"}],
            },
            auth,
        )
        self.assertEqual(code, 403)
        self.assertEqual(err["error"], "developer_preview_required")

        # 4. Idempotency key charges Free user only ONCE on retry
        idem_headers = {**auth, "X-Request-Id": "req-unique-1"}
        payload = {
            "profileId": "google_gemini_3_5_flash_lite",
            "provider": "mock",
            "reasoningLevel": "medium",
            "messages": [{"role": "user", "content": "Объясни теорему Пифагора"}],
        }
        code1, res1 = self.request("POST", "/v1/ai/chat", payload, idem_headers)
        self.assertEqual(code1, 200)
        self.assertEqual(res1["quota"]["usedToday"], 1)
        self.assertEqual(res1["quota"]["remainingToday"], 24)

        code2, res2 = self.request("POST", "/v1/ai/chat", payload, idem_headers)
        self.assertEqual(code2, 200)
        self.assertEqual(res2["quota"]["usedToday"], 1)
        self.assertEqual(res1["content"], res2["content"])

        # 5. SSE streaming works
        code3, sse = self.request("POST", "/v1/ai/chat/stream", payload, auth)
        self.assertEqual(code3, 200)
        self.assertIn('"delta":', sse)
        self.assertIn('"done": true', sse)

        # 6. Invalid promo rejected cleanly
        code, bad_fmt = self.request("POST", "/v1/promos/redeem", {"code": "BAD"}, auth)
        self.assertEqual(code, 400)
        code, not_found = self.request("POST", "/v1/promos/redeem", {"code": "SF-LTU-0000-0000-0000"}, auth)
        self.assertEqual(code, 404)
        self.assertEqual(not_found["error"], "promo_not_found")

        # 7. Single-use Lifetime Tester Unlimited promo redemption
        self.assertEqual(len(self.promos), 20)
        self.assertEqual(len(set(self.promos)), 20)
        promo_code = self.promos[0]
        code, redeemed = self.request("POST", "/v1/promos/redeem", {"code": promo_code}, auth)
        self.assertEqual(code, 200)
        self.assertEqual(redeemed["tier"], "LIFETIME")
        self.assertEqual(redeemed["licenseCategory"], "Lifetime Tester Unlimited")
        self.assertTrue(redeemed["quota"]["unlimitedDailyRequests"])
        self.assertTrue(redeemed["quota"]["experimentalProfiles"])
        self.assertTrue(redeemed["quota"]["allReasoningLevels"])
        self.assertTrue(redeemed["quota"]["cloudScheduleImport"])
        self.assertTrue(redeemed["quota"]["cloudHomeworkImport"])

        # 8. Replay same promo rejected (409)
        code, replay = self.request("POST", "/v1/promos/redeem", {"code": promo_code}, auth)
        self.assertEqual(code, 409)
        self.assertEqual(replay["error"], "promo_already_used")

        # 9. Lifetime Tester Unlimited can access experimental profiles AND exceed 20 reqs/day!
        for i in range(25):
            c, r = self.request(
                "POST",
                "/v1/ai/chat",
                {
                    "profileId": "anthropic_claude_fable_5_2",
                    "provider": "mock",
                    "reasoningLevel": "xhigh",
                    "messages": [{"role": "user", "content": f"Сложный вопрос #{i}"}],
                },
                auth,
            )
            self.assertEqual(c, 200)
            self.assertEqual(r["effectiveReasoning"], "high")

        # 10. Re-login after reinstall restores Lifetime Tester Unlimited license
        code, relogin = self.request(
            "POST", "/v1/auth/login", {"email": "student@example.com", "password": "secret123"}
        )
        self.assertEqual(code, 200)
        self.assertEqual(relogin["user"]["tier"], "LIFETIME")
        self.assertEqual(relogin["user"]["licenseCategory"], "Lifetime Tester Unlimited")
        self.assertTrue(relogin["quota"]["unlimitedDailyRequests"])

    def test_free_daily_quota_exhaustion_429(self) -> None:
        code, reg = self.request(
            "POST", "/v1/auth/register", {"email": "quota@example.com", "password": "secret123"}
        )
        self.assertEqual(code, 201)
        auth = {"Authorization": f"Bearer {reg['token']}"}
        for i in range(25):
            c, _ = self.request(
                "POST",
                "/v1/ai/chat",
                {
                    "profileId": "google_gemini_3_5_flash_lite",
                    "provider": "mock",
                    "messages": [{"role": "user", "content": f"Вопрос {i}"}],
                },
                auth,
            )
            self.assertEqual(c, 200)
        c26, r26 = self.request(
            "POST",
            "/v1/ai/chat",
            {
                "profileId": "google_gemini_3_5_flash_lite",
                "provider": "mock",
                "messages": [{"role": "user", "content": "26-й вопрос"}],
            },
            auth,
        )
        self.assertEqual(c26, 429)
        self.assertEqual(r26["error"], "quota_exceeded")
        self.assertEqual(r26["quota"]["remainingToday"], 0)
        self.assertGreater(r26["resetAtEpochMs"], 0)

    def test_real_gemini_thinking_levels_and_three_keys_no_quota_bypass(self) -> None:
        # Configure 3 test keys ONLY in memory for this unit test
        srv.KEY_MANAGER.configure_slot_for_test(1, "TEST_KEY_SLOT_ONE_1111")
        srv.KEY_MANAGER.configure_slot_for_test(2, "TEST_KEY_SLOT_TWO_2222")
        srv.KEY_MANAGER.configure_slot_for_test(3, "TEST_KEY_SLOT_THREE_3333")
        srv.KEY_MANAGER.select_slot(1)
        prev_activated = srv.CLOUD_PROVIDER_ACTIVATED
        srv.CLOUD_PROVIDER_ACTIVATED = True
        try:
            # Admin status hides raw key strings and explicitly confirms autoRotation=False
            admin_hdr = {"X-Admin-Token": "test-admin-secret"}
            c, st = self.request("GET", "/v1/admin/keys/status", headers=admin_hdr)
            self.assertEqual(c, 200)
            self.assertEqual(st["configuredCount"], 3)
            self.assertEqual(st["activeSlot"], 1)
            self.assertFalse(st["autoRotationOnQuotaExhaustion"])
            self.assertNotIn("TEST_KEY_SLOT_ONE_1111", json.dumps(st))

            # Explicit admin selection works
            c, st2 = self.request("POST", "/v1/admin/keys/select", {"slot": 2}, admin_hdr)
            self.assertEqual(c, 200)
            self.assertEqual(st2["activeSlot"], 2)

            # Verify outgoing Gemini payload changes thinkingConfig.thinkingLevel for every UI level!
            captured_payloads: list[tuple[dict, str]] = []

            def fake_urlopen(req: urllib.request.Request, timeout: int = 90):
                body = json.loads(req.data.decode("utf-8"))
                captured_payloads.append((body, req.get_header("X-goog-api-key") or ""))
                return _FakeHttpResponse(
                    {
                        "candidates": [{"content": {"parts": [{"text": "OK"}]}}],
                        "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 4},
                    }
                )

            with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
                expectations = [
                    ("minimal", "minimal"),
                    ("low", "low"),
                    ("medium", "medium"),
                    ("high", "high"),
                    ("xhigh", "high"),
                    ("max", "high"),
                ]
                for requested, expected_wire in expectations:
                    _, _, _, eff, model = srv.call_gemini(
                        messages=[{"role": "user", "content": "2+2?"}],
                        system_prompt="Prompt",
                        reasoning_level=requested,
                        max_output_tokens=1024,
                        temperature=0.4,
                        top_p=0.9,
                    )
                    self.assertEqual(eff, expected_wire)
                    self.assertEqual(model, "gemini-3.5-flash-lite")

            self.assertEqual(len(captured_payloads), 6)
            sent_levels = [p["generationConfig"]["thinkingConfig"]["thinkingLevel"] for p, _ in captured_payloads]
            self.assertEqual(sent_levels, ["minimal", "low", "medium", "high", "high", "high"])
            # Key sent strictly via header for slot 2
            self.assertTrue(all(k == "TEST_KEY_SLOT_TWO_2222" for _, k in captured_payloads))

            # Simulate HTTP 429 quota exhaustion: MUST NOT switch to slot 1 or 3, MUST report retryAfterSeconds!
            def fake_429(req: urllib.request.Request, timeout: int = 90):
                err_json = json.dumps({"error": {"code": 429, "details": [{"retryDelay": "45s"}]}}).encode("utf-8")
                raise urllib.error.HTTPError(
                    req.full_url, 429, "Too Many Requests", {"Retry-After": "45"}, io.BytesIO(err_json)
                )

            with mock.patch("urllib.request.urlopen", side_effect=fake_429):
                with self.assertRaises(srv.UpstreamRateLimitError) as ctx:
                    srv.call_gemini(
                        messages=[{"role": "user", "content": "test"}],
                        system_prompt="",
                        reasoning_level="medium",
                        max_output_tokens=512,
                    )
                self.assertEqual(ctx.exception.retry_after_seconds, 45)
                # Active slot MUST remain 2 (zero automatic quota bypass!)
                self.assertEqual(srv.KEY_MANAGER.active_slot(), 2)
        finally:
            srv.CLOUD_PROVIDER_ACTIVATED = prev_activated
            srv.KEY_MANAGER.configure_slot_for_test(1, "")
            srv.KEY_MANAGER.configure_slot_for_test(2, "")
            srv.KEY_MANAGER.configure_slot_for_test(3, "")

    def test_developer_keys_activation_security_revocation_and_non_admin_isolation(self) -> None:
        admin_hdr = {"X-Admin-Token": "test-admin-secret"}

        # 1. Admin generates 20 unique Developer keys
        code, gen = self.request("POST", "/v1/admin/developer-keys/generate", {"count": 20}, admin_hdr)
        self.assertEqual(code, 201)
        self.assertEqual(gen["count"], 20)
        keys = gen["keys"]
        self.assertEqual(len({k["key"] for k in keys}), 20)
        key1 = keys[0]["key"]
        key1_id = keys[0]["id"]

        # Verify plaintext key is NEVER stored in SQLite (only salted SHA-256 hash)
        raw_db_bytes = self.db_path.read_bytes()
        self.assertNotIn(key1.encode("utf-8"), raw_db_bytes)

        # 2. Register User A, User B, and brute-force test User C
        _, reg_a = self.request("POST", "/v1/auth/register", {"email": "deva@example.com", "password": "secret123"})
        _, reg_b = self.request("POST", "/v1/auth/register", {"email": "devb@example.com", "password": "secret123"})
        _, reg_c = self.request("POST", "/v1/auth/register", {"email": "brute@example.com", "password": "secret123"})
        auth_a = {"Authorization": f"Bearer {reg_a['token']}"}
        auth_b = {"Authorization": f"Bearer {reg_b['token']}"}
        auth_c = {"Authorization": f"Bearer {reg_c['token']}"}

        # 3. Brute-force protection on User C: 5 invalid attempts -> 6th blocked with 429
        for i in range(5):
            c_bad, _ = self.request(
                "POST",
                "/v1/developer-keys/activate",
                {"key": f"SF-DEV-AAAAAA-BBBBBB-CCCC0{i}"},
                auth_c,
            )
            self.assertEqual(c_bad, 404)
        c_rl, rl_body = self.request(
            "POST",
            "/v1/developer-keys/activate",
            {"key": key1},
            auth_c,
        )
        self.assertEqual(c_rl, 429)
        self.assertEqual(rl_body["error"], "rate_limited")

        # 4. User A activates key #1 with X-Idempotency-Key
        idem_hdr = {**auth_a, "X-Idempotency-Key": "dev-idem-001"}
        c_act, act = self.request("POST", "/v1/developer-keys/activate", {"key": key1}, idem_hdr)
        self.assertEqual(c_act, 200)
        self.assertEqual(act["tier"], "DEVELOPER")
        self.assertFalse(act["isAdmin"])
        self.assertTrue(act["quota"]["unlimitedDailyRequests"])
        self.assertTrue(act["quota"]["chatHistory"])
        self.assertEqual(act["quota"]["maxContextTokens"], 1_000_000)

        # 5. Replay protection: repeating same X-Idempotency-Key returns same 200 safely
        c_rep, rep = self.request("POST", "/v1/developer-keys/activate", {"key": key1}, idem_hdr)
        self.assertEqual(c_rep, 200)
        self.assertEqual(rep["tier"], "DEVELOPER")

        # 6. Single-account binding: User B CANNOT activate User A's key (409)
        c_dup, dup = self.request("POST", "/v1/developer-keys/activate", {"key": key1}, auth_b)
        self.assertEqual(c_dup, 409)
        self.assertEqual(dup["error"], "developer_key_already_bound")

        # 7. Non-admin isolation: Developer token MUST NEVER access admin endpoints (403)
        for method, ep, body in [
            ("GET", "/v1/admin/keys/status", None),
            ("GET", "/v1/admin/developer-keys/list", None),
            ("POST", "/v1/admin/developer-keys/generate", {"count": 1}),
            ("POST", "/v1/admin/developer-keys/revoke", {"keyId": key1_id}),
        ]:
            c_adm, _ = self.request(method, ep, body, auth_a)
            self.assertEqual(c_adm, 403, f"Developer must not access {ep}")

        # 8. Developer enjoys unlimited internal quota (25 requests) + trusted model metadata
        for i in range(25):
            c_chat, chat = self.request(
                "POST",
                "/v1/ai/chat",
                {
                    "profileId": "anthropic_claude_fable_5_2",
                    "provider": "mock",
                    "reasoningLevel": "high",
                    "messages": [{"role": "user", "content": f"Dev query {i}"}],
                },
                auth_a,
            )
            self.assertEqual(c_chat, 200)
            self.assertIn("resolvedModelName", chat)
            self.assertIn("resolvedModelProvider", chat)
            self.assertEqual(chat["maxContextTokens"], 1_000_000)

        # 9. Admin revokes User A's Developer key -> privileges revoked IMMEDIATELY!
        c_rev, rev = self.request("POST", "/v1/admin/developer-keys/revoke", {"keyId": key1_id, "reason": "test_revoke"}, admin_hdr)
        self.assertEqual(c_rev, 200)
        self.assertTrue(rev["ok"])

        c_st, st = self.request("GET", "/v1/developer-keys/status", headers=auth_a)
        self.assertEqual(c_st, 200)
        self.assertFalse(st["active"])
        self.assertTrue(st["revoked"])
        self.assertEqual(st["tier"], "FREE")

        c_me, me = self.request("GET", "/v1/auth/me", headers=auth_a)
        self.assertEqual(c_me, 200)
        self.assertEqual(me["user"]["tier"], "FREE")
        self.assertFalse(me["user"]["isDeveloper"])

        # Revoked key cannot be re-activated
        c_react, react = self.request("POST", "/v1/developer-keys/activate", {"key": key1}, auth_b)
        self.assertEqual(c_react, 403)
        self.assertEqual(react["error"], "developer_key_revoked")

    def test_shared_free_quota_chat_and_widget_ai_plus_24k_context_cap(self) -> None:
        _, reg = self.request("POST", "/v1/auth/register", {"email": "sharedfree@example.com", "password": "secret123"})
        auth = {"Authorization": f"Bearer {reg['token']}"}

        # Verify Free tier caps context at 24,000 tokens and trims oversized conversations cleanly
        huge_messages = [
            {"role": "user", "content": ("Длинный учебный конспект по физике и алгебре. " * 400) + f" #{i}"}
            for i in range(10)
        ]
        c_trim, r_trim = self.request(
            "POST",
            "/v1/ai/chat",
            {"profileId": "google_gemini_3_5_flash_lite", "provider": "mock", "messages": huge_messages},
            auth,
        )
        self.assertEqual(c_trim, 200)
        self.assertTrue(r_trim["contextTrimmed"])
        self.assertEqual(r_trim["maxContextTokens"], 24000)
        self.assertEqual(r_trim["quota"]["usedToday"], 1)

        # Spend 11 more via AI Chat (total = 12)
        for i in range(11):
            c, r = self.request(
                "POST",
                "/v1/ai/chat",
                {"profileId": "google_gemini_3_5_flash_lite", "provider": "mock", "messages": [{"role": "user", "content": f"Q{i}"}]},
                auth,
            )
            self.assertEqual(c, 200)
            self.assertEqual(r["quota"]["usedToday"], 2 + i)

        # Spend the remaining quota in the widget designer (12 + 13 = 25).
        for i in range(13):
            c, r = self.request(
                "POST",
                "/v1/ai/widgets/customize",
                {"systemPrompt": "sys", "userPrompt": f"Liquid Glass style {i}", "provider": "mock"},
                {**auth, "X-Request-Id": f"widget-{i}"},
            )
            self.assertEqual(c, 200)
            self.assertIn("patchJson", r)
            self.assertEqual(r["quota"]["usedToday"], 13 + i)
            self.assertEqual(r["quota"]["remainingToday"], 12 - i)

        replay_code, replay = self.request(
            "POST", "/v1/ai/widgets/customize",
            {"systemPrompt": "sys", "userPrompt": "Liquid Glass style 12", "provider": "mock"},
            {**auth, "X-Request-Id": "widget-12"},
        )
        self.assertEqual(replay_code, 200)
        self.assertEqual(replay["quota"]["usedToday"], 25)

        # 51st request blocked on BOTH AI Widget Customizer AND AI Chat!
        c_w51, r_w51 = self.request(
            "POST",
            "/v1/ai/widgets/customize",
            {"systemPrompt": "sys", "userPrompt": "One more style", "provider": "mock"},
            auth,
        )
        self.assertEqual(c_w51, 429)
        self.assertEqual(r_w51["error"], "quota_exceeded")

        c_c51, r_c51 = self.request(
            "POST",
            "/v1/ai/chat",
            {"profileId": "google_gemini_3_5_flash_lite", "provider": "mock", "messages": [{"role": "user", "content": "Blocked"}]},
            auth,
        )
        self.assertEqual(c_c51, 429)
        self.assertEqual(r_c51["error"], "quota_exceeded")

    def test_gemini_v1beta_streaming_and_json_gateway(self) -> None:
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        captured: list[tuple[str, str, bytes]] = []

        class FakeGoogleUpstream(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length)
                captured.append((self.path, self.headers.get("x-goog-api-key", ""), raw))
                if "streamGenerateContent" in self.path:
                    sse = (
                        'data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Через "}]}}]}\n\n'
                        'data: {"candidates":[{"content":{"role":"model","parts":[{"text":"сервер!"}]}},{"finishReason":"STOP"}]}\n\n'
                    ).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(sse)
                    self.wfile.flush()
                    self.close_connection = True
                else:
                    body = json.dumps({"candidates": [{"content": {"parts": [{"text": '{"ok":true}'}]}}]}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json; charset=utf-8")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(body)
                    self.close_connection = True

        upstream = ThreadingHTTPServer(("127.0.0.1", 0), FakeGoogleUpstream)
        up_port = upstream.server_address[1]
        up_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        up_thread.start()

        prev_upstream = srv.GEMINI_UPSTREAM_BASE
        prev_activated = srv.CLOUD_PROVIDER_ACTIVATED
        prev_slot = srv.KEY_MANAGER.active_slot()
        try:
            srv.GEMINI_UPSTREAM_BASE = f"http://127.0.0.1:{up_port}"
            srv.CLOUD_PROVIDER_ACTIVATED = True
            srv.KEY_MANAGER.configure_slot_for_test(1, "SERVER-KEY-001")
            srv.KEY_MANAGER.configure_slot_for_test(2, "SERVER-KEY-002")
            srv.KEY_MANAGER.select_slot(1)

            # 1. The public Android client marker does not authorize requests.
            c_nohdr, _ = self.request(
                "POST",
                "/v1beta/models/gemini-3.5-flash-lite:generateContent",
                {"contents": [{"role": "user", "parts": [{"text": "hi"}]}]},
                {"X-SchoolFlow-Client": "schoolflow-android"},
            )
            self.assertEqual(c_nohdr, 401)
            _, transport_user = self.request("POST", "/v1/auth/register", {
                "email": "transport@example.com", "password": "secret123",
            })
            transport_auth = {
                "Authorization": f"Bearer {transport_user['token']}",
                "X-SchoolFlow-Turn": "gateway-stream",
            }

            # 2. Disallowed model -> 403
            c_model, _ = self.request(
                "POST",
                "/v1beta/models/gemini-ultra-secret:generateContent",
                {"contents": [{"role": "user", "parts": [{"text": "hi"}]}]},
                transport_auth,
            )
            self.assertEqual(c_model, 403)

            # 3. Live SSE streaming with Function Calling tools -> injects server key, streams SSE chunks cleanly
            req = urllib.request.Request(
                f"{self.base}/v1beta/models/gemini-3.5-flash-lite:streamGenerateContent?alt=sse",
                data=json.dumps({
                    "contents": [{"role": "user", "parts": [{"text": "Какой урок?"}]}],
                    "tools": [{"functionDeclarations": [{"name": "get_current_lesson", "description": "test"}]}],
                }).encode("utf-8"),
                headers={
                    **transport_auth,
                    "Content-Type": "application/json",
                    "x-goog-api-key": "CLIENT-IGNORED-KEY",
                },
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                self.assertEqual(resp.status, 200)
                sse_text = resp.read().decode("utf-8")
            self.assertIn("Через ", sse_text)
            self.assertIn("сервер!", sse_text)

            # 4. Non-streaming structured JSON endpoint works
            c_gen, gen_body = self.request(
                "POST",
                "/v1beta/models/gemini-3.5-flash-lite:generateContent",
                {"contents": [{"role": "user", "parts": [{"text": "json"}]}]},
                {**transport_auth, "X-SchoolFlow-Turn": "gateway-json"},
            )
            self.assertEqual(c_gen, 200)
            self.assertIn("candidates", gen_body)

            # Verify upstream received server-side keys (never client ignored key) and full tools payload!
            self.assertEqual(len(captured), 2)
            self.assertIn(captured[0][1], ("SERVER-KEY-001", "SERVER-KEY-002"))
            self.assertNotEqual(captured[0][1], "CLIENT-IGNORED-KEY")
            self.assertIn(b"get_current_lesson", captured[0][2])

            # Both transport modes share one Free balance and tool rounds reuse the same request ID.
            _, user = self.request("POST", "/v1/auth/register", {"email": "native@example.com", "password": "secret123"})
            auth = {"Authorization": f"Bearer {user['token']}", "X-SchoolFlow-Client": "schoolflow-android"}
            self.request("POST", "/v1/ai/widgets/customize",
                         {"userPrompt": "Настрой стиль", "provider": "mock"}, auth)
            gateway = "/v1beta/models/gemini-3.5-flash-lite:"
            contents = [{"role": "user", "parts": [{"text": "Расписание на сегодня"}]}]
            turn = {**auth, "X-SchoolFlow-Turn": "same-turn"}
            c1, _ = self.request("POST", gateway + "streamGenerateContent?alt=sse", {"contents": contents}, turn)
            self.assertEqual(c1, 200)
            tool_round = contents + [
                {"role": "model", "parts": [{"functionCall": {"name": "get_current_lesson"}}]},
                {"role": "user", "parts": [{"functionResponse": {"name": "get_current_lesson", "response": {"room": "11"}}}]},
            ]
            c2, _ = self.request("POST", gateway + "streamGenerateContent?alt=sse", {"contents": tool_round}, turn)
            self.assertEqual(c2, 200)
            c3, _ = self.request("POST", gateway + "generateContent",
                                 {"contents": [{"role": "user", "parts": [{"text": "Другой запрос"}]}]}, turn)
            self.assertEqual(c3, 409)
            _, status = self.request("GET", "/v1/auth/me", headers=auth)
            self.assertEqual(status["quota"]["usedToday"], 2)

            with srv.DB_LOCK, srv.CONN:
                srv.CONN.execute("UPDATE daily_usage SET request_count=24 WHERE user_id=?", (user["user"]["id"],))
            from concurrent.futures import ThreadPoolExecutor
            with ThreadPoolExecutor(max_workers=2) as pool:
                codes = list(pool.map(lambda i: self.request("POST", gateway + "generateContent",
                    {"contents": contents}, {**auth, "X-SchoolFlow-Turn": f"pending-{i}"})[0], range(2)))
            self.assertEqual(sorted(codes), [200, 429])
            _, status = self.request("GET", "/v1/auth/me", headers=auth)
            self.assertEqual(status["quota"]["remainingToday"], 0)

            tomorrow = srv.utc_now() + srv.datetime.timedelta(days=1)
            with mock.patch.object(srv, "utc_now", return_value=tomorrow):
                _, status = self.request("GET", "/v1/auth/me", headers=auth)
                self.assertEqual(status["quota"]["remainingToday"], 25)

        finally:
            srv.GEMINI_UPSTREAM_BASE = prev_upstream
            srv.CLOUD_PROVIDER_ACTIVATED = prev_activated
            srv.KEY_MANAGER.configure_slot_for_test(1, "")
            srv.KEY_MANAGER.configure_slot_for_test(2, "")
            srv.KEY_MANAGER._active_slot = prev_slot
            upstream.shutdown()
            upstream.server_close()

    def test_gemini_gateway_error_classification_and_no_auto_rotation(self) -> None:
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        mode = {"status": 200, "body": {"candidates": [{"content": {"parts": [{"text": "ok"}]}}]}}
        seen_keys: list[str] = []
        seen_levels: list[str] = []

        class ControlledUpstream(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            def log_message(self, fmt, *args): pass
            def do_POST(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                parsed = json.loads(raw.decode("utf-8"))
                lvl = ((parsed.get("generationConfig") or {}).get("thinkingConfig") or {}).get("thinkingLevel")
                if lvl:
                    seen_levels.append(lvl)
                seen_keys.append(self.headers.get("x-goog-api-key", ""))
                st = mode["status"]
                body = json.dumps(mode["body"]).encode("utf-8")
                self.send_response(st)
                self.send_header("Content-Type", "application/json")
                if st == 429:
                    self.send_header("Retry-After", "12")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        upstream = ThreadingHTTPServer(("127.0.0.1", 0), ControlledUpstream)
        up_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        up_thread.start()
        prev_upstream = srv.GEMINI_UPSTREAM_BASE
        prev_activated = srv.CLOUD_PROVIDER_ACTIVATED
        prev_slot = srv.KEY_MANAGER.active_slot()
        try:
            srv.GEMINI_UPSTREAM_BASE = f"http://127.0.0.1:{upstream.server_address[1]}"
            srv.KEY_MANAGER.configure_slot_for_test(1, "ACTIVE-KEY-1")
            srv.KEY_MANAGER.configure_slot_for_test(2, "BACKUP-KEY-2")
            srv.KEY_MANAGER.select_slot(1)
            _, user = self.request("POST", "/v1/auth/register", {"email": "gw235@example.com", "password": "secret123"})
            hdr = {"Authorization": f"Bearer {user['token']}"}
            gw = "/v1beta/models/gemini-3.5-flash-lite:generateContent"
            payload = {"contents": [{"role": "user", "parts": [{"text": "2+2"}]}], "generationConfig": {"thinkingConfig": {"thinkingLevel": "low"}}}

            # 1. Disabled flag -> 503 PROVIDER_NOT_ACTIVATED
            srv.CLOUD_PROVIDER_ACTIVATED = False
            c, body = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": "t-off"})
            self.assertEqual(c, 503)
            self.assertEqual(body["error"]["status"], "PROVIDER_NOT_ACTIVATED")

            # 2. Active slot used strictly (no round-robin), thinkingLevel normalized to uppercase
            srv.CLOUD_PROVIDER_ACTIVATED = True
            for i in range(3):
                c, _ = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": f"t-ok-{i}"})
                self.assertEqual(c, 200)
            self.assertEqual(seen_keys, ["ACTIVE-KEY-1", "ACTIVE-KEY-1", "ACTIVE-KEY-1"])
            self.assertEqual(seen_levels, ["LOW", "LOW", "LOW"])

            # 3. HTTP 429 MUST NOT rotate to BACKUP-KEY-2
            before = len(seen_keys)
            mode["status"] = 429
            mode["body"] = {"error": {"message": "Quota exceeded ACTIVE-KEY-1"}}
            c, body = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": "t-429"})
            self.assertEqual(c, 429)
            self.assertEqual(body["error"]["status"], "QUOTA_EXHAUSTED")
            self.assertNotIn("ACTIVE-KEY-1", json.dumps(body))
            self.assertEqual(len(seen_keys), before + 1)

            # 4. 404 model unavailable, 400 region, 400 safety
            mode["status"] = 404
            mode["body"] = {"error": {"message": "Model not found"}}
            c, body = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": "t-404"})
            self.assertEqual(c, 404)
            self.assertEqual(body["error"]["status"], "MODEL_UNAVAILABLE")

            mode["status"] = 400
            mode["body"] = {"error": {"message": "User location is not supported"}}
            c, body = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": "t-geo"})
            self.assertEqual(c, 403)
            self.assertEqual(body["error"]["status"], "REGION_RESTRICTED")

            mode["status"] = 400
            mode["body"] = {"error": {"message": "Request blocked by safety"}}
            c, body = self.request("POST", gw, payload, {**hdr, "X-SchoolFlow-Turn": "t-safe"})
            self.assertEqual(c, 400)
            self.assertEqual(body["error"]["status"], "SAFETY_BLOCKED")
        finally:
            srv.GEMINI_UPSTREAM_BASE = prev_upstream
            srv.CLOUD_PROVIDER_ACTIVATED = prev_activated
            srv.KEY_MANAGER.configure_slot_for_test(1, "")
            srv.KEY_MANAGER.configure_slot_for_test(2, "")
            srv.KEY_MANAGER._active_slot = prev_slot
            upstream.shutdown()
            upstream.server_close()


if __name__ == "__main__":
    unittest.main()
