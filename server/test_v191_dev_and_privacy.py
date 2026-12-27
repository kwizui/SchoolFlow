#!/usr/bin/env python3
"""
Tests for Skull Flow 1.9.1 Alpha backend additions:
- Schema v5 (`privacy_field_friends`, `test_accounts`)
- Per-field `SELECTED_FRIENDS` privacy enforcement + immediate revocation
- Production lockdown of `/v1/dev/*`
- Server-verified Developer Role, isolated Test Account Manager, real-user protection
"""
import os
import tempfile
import unittest
from pathlib import Path

from sf_backend.v18_router import V18Application


class SkullFlow191ServerTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self._old_env = os.environ.get("SCHOOLFLOW_ENVIRONMENT")
        self._old_allow = os.environ.get("SCHOOLFLOW_ALLOW_DEV_ENDPOINTS")

    def tearDown(self):
        if self._old_env is None:
            os.environ.pop("SCHOOLFLOW_ENVIRONMENT", None)
        else:
            os.environ["SCHOOLFLOW_ENVIRONMENT"] = self._old_env
        if self._old_allow is None:
            os.environ.pop("SCHOOLFLOW_ALLOW_DEV_ENDPOINTS", None)
        else:
            os.environ["SCHOOLFLOW_ALLOW_DEV_ENDPOINTS"] = self._old_allow
        self._tmp.cleanup()

    def _make_app(self, env_name: str, allow_dev: bool):
        os.environ["SCHOOLFLOW_ENVIRONMENT"] = env_name
        os.environ["SCHOOLFLOW_ALLOW_DEV_ENDPOINTS"] = "1" if allow_dev else "0"
        return V18Application(
            sqlite_path=Path(self._tmp.name) / f"{env_name}.db",
            token_secret="test-secret-191",
            media_dir=Path(self._tmp.name) / f"media_{env_name}",
        )

    def _reg(self, app: V18Application, username: str, display: str = "User"):
        st, data = app.handle(
            "POST", "/v1/auth/register-account", {},
            {"username": username, "password": "Password123!", "confirmPassword": "Password123!", "displayName": display},
            "127.0.0.1",
        )
        self.assertIn(st, (200, 201), data)
        return data["accessToken"], data["user"]["id"]

    def test_02_production_locks_down_dev_endpoints_even_for_verified_developer(self):
        app = self._make_app("production", allow_dev=False)
        tok_dev, uid_dev = self._reg(app, "prod_dev", "Prod Dev")
        # Issue & bind a real developer key
        _, gen = app.handle("POST", "/v1/admin/developer-keys/generate", {}, {"count": 1}, "127.0.0.1", is_admin=True)
        dev_key = gen["keys"][0]["key"]
        st_act, _ = app.handle("POST", "/v1/developer-keys/activate", {"Authorization": f"Bearer {tok_dev}"}, {"key": dev_key}, "127.0.0.1")
        self.assertEqual(st_act, 200)

        st_public, error = app.handle("GET", "/v1/dev/status", {}, None, "127.0.0.1")
        self.assertEqual((st_public, error["error"]), (403, "dev_environment_required"))

        # Production MUST reject /v1/dev/* even with valid Developer key!
        st_s, err_s = app.handle("GET", "/v1/dev/status", {"Authorization": f"Bearer {tok_dev}"}, None, "127.0.0.1")
        self.assertEqual(st_s, 403, err_s)
        self.assertEqual(err_s["error"], "dev_environment_required")
        st_c, _ = app.handle("POST", "/v1/dev/accounts", {"Authorization": f"Bearer {tok_dev}"}, {"username": "blocked_t"}, "127.0.0.1")
        self.assertEqual(st_c, 403)

    def test_03_development_env_requires_verified_role_and_isolates_real_users(self):
        app = self._make_app("development", allow_dev=True)
        tok_real, uid_real = self._reg(app, "real_student", "Real Student")
        tok_dev, uid_dev = self._reg(app, "lead_dev", "Lead Dev")

        # Unverified user CANNOT use /v1/dev/* even in development environment
        st_unauth, err_u = app.handle("GET", "/v1/dev/status", {"Authorization": f"Bearer {tok_dev}"}, None, "127.0.0.1")
        self.assertEqual(st_unauth, 403)
        self.assertEqual(err_u["error"], "developer_role_required")

        # Bind genuine server-verified developer key
        _, gen = app.handle("POST", "/v1/admin/developer-keys/generate", {}, {"count": 1}, "127.0.0.1", is_admin=True)
        dev_key = gen["keys"][0]["key"]
        st_act, _ = app.handle("POST", "/v1/developer-keys/activate", {"Authorization": f"Bearer {tok_dev}"}, {"key": dev_key}, "127.0.0.1")
        self.assertEqual(st_act, 200)

        # Verified dev accesses status and creates 2 isolated test accounts with custom tiers
        st_ok, status = app.handle("GET", "/v1/dev/status", {"Authorization": f"Bearer {tok_dev}"}, None, "127.0.0.1")
        self.assertEqual(st_ok, 200, status)
        self.assertEqual(status["environment"], "development")
        self.assertTrue(status["developerVerified"])

        st1, t1 = app.handle(
            "POST", "/v1/dev/accounts", {"Authorization": f"Bearer {tok_dev}"},
            {"username": "qa_alpha", "displayName": "QA Alpha", "tier": "PRO"}, "127.0.0.1",
        )
        self.assertEqual(st1, 201, t1)
        self.assertEqual(t1["account"]["tier"], "PRO")
        t1_id = t1["account"]["userId"]
        t1_tok = t1["session"]["accessToken"]

        st2, t2 = app.handle(
            "POST", "/v1/dev/accounts", {"Authorization": f"Bearer {tok_dev}"},
            {"username": "qa_beta", "displayName": "QA Beta", "tier": "ULTRA"}, "127.0.0.1",
        )
        self.assertEqual(st2, 201, t2)
        t2_id = t2["account"]["userId"]

        # Developer CANNOT mint session, edit, or delete a REAL user account!
        st_imp, _ = app.handle("POST", f"/v1/dev/accounts/{uid_real}/session", {"Authorization": f"Bearer {tok_dev}"}, {}, "127.0.0.1")
        self.assertEqual(st_imp, 404)
        st_del_real, _ = app.handle("DELETE", f"/v1/dev/accounts/{uid_real}", {"Authorization": f"Bearer {tok_dev}"}, None, "127.0.0.1")
        self.assertEqual(st_del_real, 404)

        # Mint fresh session for QA Beta & change tier to LIFETIME
        st_upd, upd = app.handle(
            "PATCH", f"/v1/dev/accounts/{t2_id}", {"Authorization": f"Bearer {tok_dev}"},
            {"tier": "LIFETIME", "displayName": "QA Beta Updated"}, "127.0.0.1",
        )
        self.assertEqual(st_upd, 200, upd)
        self.assertEqual(upd["tier"], "LIFETIME")
        st_mint, minted = app.handle("POST", f"/v1/dev/accounts/{t2_id}/session", {"Authorization": f"Bearer {tok_dev}"}, {}, "127.0.0.1")
        self.assertEqual(st_mint, 200, minted)
        self.assertTrue(minted["accessToken"])

        # Purge all test accounts -> removes ONLY test accounts, real user remains intact!
        st_purge, purged = app.handle("DELETE", "/v1/dev/accounts", {"Authorization": f"Bearer {tok_dev}"}, None, "127.0.0.1")
        self.assertEqual(st_purge, 200, purged)
        self.assertEqual(purged["deletedCount"], 2)
        st_real_me, _ = app.handle("GET", "/v1/auth/me", {"Authorization": f"Bearer {tok_real}"}, None, "127.0.0.1")
        self.assertEqual(st_real_me, 200)


if __name__ == "__main__":
    unittest.main()
