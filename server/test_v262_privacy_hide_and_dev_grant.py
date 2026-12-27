"""Tests for Skull Flow 2.6.2-alpha:
- Schema v10 (`class_rating_hidden_slots`)
- Pro+ / Developer-key gated rating hide shield (opaque SHA-256 hashes only)
- Auto-drop when Pro expires or Developer key is revoked
- Server-verified Developer key subscription grants (`POST /v1/developer/subscriptions/grant`)
"""
from __future__ import annotations

import hashlib
import os
import tempfile
import unittest
from pathlib import Path

from sf_backend.v18_router import V18Application


def _scope(seed: str) -> str:
    return hashlib.sha256(seed.encode("utf-8")).hexdigest()


def _slot_hash(scope: str, guid: str) -> str:
    return hashlib.sha256(f"sf-hide-slot|{scope.lower()}|{guid.lower()}".encode("utf-8")).hexdigest()


class TestV262PrivacyHideAndDevGrant(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self._old_env = os.environ.get("SCHOOLFLOW_ENVIRONMENT")
        self._old_allow = os.environ.get("SCHOOLFLOW_ALLOW_DEV_ENDPOINTS")
        os.environ["SCHOOLFLOW_ENVIRONMENT"] = "production"
        os.environ["SCHOOLFLOW_ALLOW_DEV_ENDPOINTS"] = "0"
        self._now = 1_700_000_000.0
        self.app = V18Application(
            sqlite_path=Path(self._tmp.name) / "v262.db",
            token_secret="test-secret-262",
            media_dir=Path(self._tmp.name) / "media",
            clock=lambda: self._now,
        )

    def tearDown(self) -> None:
        if self._old_env is None:
            os.environ.pop("SCHOOLFLOW_ENVIRONMENT", None)
        else:
            os.environ["SCHOOLFLOW_ENVIRONMENT"] = self._old_env
        if self._old_allow is None:
            os.environ.pop("SCHOOLFLOW_ALLOW_DEV_ENDPOINTS", None)
        else:
            os.environ["SCHOOLFLOW_ALLOW_DEV_ENDPOINTS"] = self._old_allow
        self._tmp.cleanup()

    def _reg(self, username: str, display: str) -> tuple[str, str]:
        st, data = self.app.handle(
            "POST",
            "/v1/auth/register-account",
            {},
            {"username": username, "password": "Password123!", "confirmPassword": "Password123!", "displayName": display},
            "127.0.0.1",
        )
        self.assertIn(st, (200, 201), data)
        return data["accessToken"], data["user"]["id"]

    def _issue_and_activate_dev(self, token: str) -> str:
        st_g, gen = self.app.handle("POST", "/v1/admin/developer-keys/generate", {}, {"count": 1}, "127.0.0.1", is_admin=True)
        self.assertEqual(st_g, 201, gen)
        key_id = gen["keys"][0]["id"]
        dev_key = gen["keys"][0]["key"]
        st_a, act = self.app.handle("POST", "/v1/developer-keys/activate", {"Authorization": f"Bearer {token}"}, {"key": dev_key}, "127.0.0.1")
        self.assertEqual(st_a, 200, act)
        return key_id

    def test_hide_requires_pro_or_dev_and_dev_can_grant_subscriptions(self) -> None:
        self.assertEqual(self.app.db.schema_version(), 10)
        scope = _scope("mesh|class|801")
        tok_dev, uid_dev = self._reg("dev_owner", "Dev Owner")
        tok_dev2, _ = self._reg("dev_other", "Dev Other")
        tok_user, _ = self._reg("student_a", "Student A")
        tok_peer, _ = self._reg("student_b", "Student B")

        # Non-dev cannot grant subscriptions or hide on FREE.
        st_ng, err_ng = self.app.handle(
            "POST",
            "/v1/developer/subscriptions/grant",
            {"Authorization": f"Bearer {tok_user}"},
            {"username": "student_b", "tier": "PRO", "durationDays": 30},
            "127.0.0.1",
        )
        self.assertEqual(st_ng, 403)
        self.assertEqual(err_ng["error"], "developer_role_required")

        alice_slot = _slot_hash(scope, "aaaa-bbbb-cccc-dddd")
        st_free, err_free = self.app.handle(
            "PUT",
            "/v1/class-rating/hide",
            {"Authorization": f"Bearer {tok_user}"},
            {"classScopeHash": scope, "hiddenSlotHash": alice_slot, "hidden": True},
            "127.0.0.1",
        )
        self.assertEqual(st_free, 403)
        self.assertEqual(err_free["error"], "subscription_required")

        # Activate real server-verified Developer keys.
        key_id_1 = self._issue_and_activate_dev(tok_dev)
        self._issue_and_activate_dev(tok_dev2)

        # Grant LITE -> still CANNOT hide rating.
        st_lite, _ = self.app.handle(
            "POST",
            "/v1/developer/subscriptions/grant",
            {"Authorization": f"Bearer {tok_dev}"},
            {"username": "student_a", "tier": "LITE", "durationDays": 30},
            "127.0.0.1",
        )
        self.assertEqual(st_lite, 200)
        st_lh, _ = self.app.handle(
            "PUT",
            "/v1/class-rating/hide",
            {"Authorization": f"Bearer {tok_user}"},
            {"classScopeHash": scope, "hiddenSlotHash": alice_slot, "hidden": True},
            "127.0.0.1",
        )
        self.assertEqual(st_lh, 403)

        # Grant PRO for 1 day -> CAN hide! Also opt-in entry is removed so user never leaks.
        self.app.handle(
            "PUT",
            "/v1/class-rating/entry",
            {"Authorization": f"Bearer {tok_user}"},
            {"classScopeHash": scope, "subjectKey": "all", "periodKey": "year", "displayName": "Alice", "rankPlace": 1, "averageMark": 4.9},
            "127.0.0.1",
        )
        st_pro, pro_res = self.app.handle(
            "POST",
            "/v1/developer/subscriptions/grant",
            {"Authorization": f"Bearer {tok_dev}"},
            {"username": "student_a", "tier": "PRO", "durationDays": 1},
            "127.0.0.1",
        )
        self.assertEqual(st_pro, 200, pro_res)
        self.assertEqual(pro_res["tier"], "PRO")

        st_ok, h_res = self.app.handle(
            "PUT",
            "/v1/class-rating/hide",
            {"Authorization": f"Bearer {tok_user}"},
            {"classScopeHash": scope, "hiddenSlotHash": alice_slot, "hidden": True},
            "127.0.0.1",
        )
        self.assertEqual(st_ok, 200, h_res)
        self.assertTrue(h_res["myHidden"]["enabled"])
        self.assertTrue(h_res["myHidden"]["canHide"])
        self.assertEqual(h_res["hiddenSlotHashes"], [alice_slot])

        # Peer sees ONLY the opaque SHA-256 hash, never user_id or names.
        st_p, p_res = self.app.handle(
            "GET",
            f"/v1/class-rating/hidden?classScopeHash={scope}",
            {"Authorization": f"Bearer {tok_peer}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_p, 200)
        self.assertEqual(p_res["hiddenSlotHashes"], [alice_slot])
        self.assertFalse(p_res["myHidden"]["canHide"])

        # Dev key itself can hide in rating.
        dev_slot = _slot_hash(scope, "1111-2222-3333-4444")
        st_dh, dh_res = self.app.handle(
            "PUT",
            "/v1/class-rating/hide",
            {"Authorization": f"Bearer {tok_dev}"},
            {"classScopeHash": scope, "hiddenSlotHash": dev_slot, "hidden": True},
            "127.0.0.1",
        )
        self.assertEqual(st_dh, 200, dh_res)
        # Verified Developer sees PRO-hidden classmate in developerRevealedSlotHashes (not omitted!).
        self.assertEqual(dh_res["developerRevealedSlotHashes"], [alice_slot])
        self.assertEqual(dh_res["hiddenSlotHashes"], [dev_slot])
        self.assertTrue(dh_res["viewerIsDeveloper"])

        # Another verified Developer also sees PRO-hidden classmate, while dev_slot stays hidden.
        st_d2, d2_res = self.app.handle(
            "GET",
            f"/v1/class-rating/hidden?classScopeHash={scope}",
            {"Authorization": f"Bearer {tok_dev2}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_d2, 200)
        self.assertEqual(d2_res["developerRevealedSlotHashes"], [alice_slot])
        self.assertEqual(d2_res["hiddenSlotHashes"], [dev_slot])

        # Non-developer peer sees BOTH in hiddenSlotHashes (completely removed from list) and nothing revealed.
        st_p2, p2_res = self.app.handle(
            "GET",
            f"/v1/class-rating/hidden?classScopeHash={scope}",
            {"Authorization": f"Bearer {tok_peer}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_p2, 200)
        self.assertEqual(set(p2_res["hiddenSlotHashes"]), {alice_slot, dev_slot})
        self.assertEqual(p2_res["developerRevealedSlotHashes"], [])
        self.assertFalse(p2_res["viewerIsDeveloper"])

        # Dev cannot downgrade another active Developer key holder.
        st_conflict, err_c = self.app.handle(
            "POST",
            "/v1/developer/subscriptions/grant",
            {"Authorization": f"Bearer {tok_dev}"},
            {"username": "dev_other", "tier": "FREE", "durationDays": 0},
            "127.0.0.1",
        )
        self.assertEqual(st_conflict, 409)
        self.assertEqual(err_c["error"], "target_is_developer")

        # Lookup endpoint works for dev.
        st_lk, lk = self.app.handle(
            "GET",
            "/v1/developer/subscriptions/lookup?username=student_a",
            {"Authorization": f"Bearer {tok_dev}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_lk, 200)
        self.assertEqual(lk["tier"], "PRO")

        # Advance time 2 days (PRO expires) & revoke dev_owner key -> BOTH hidden hashes vanish automatically!
        self._now += 2 * 86_400.0
        self.app.subscriptions.revoke_developer_key(key_id=key_id_1)
        # Re-authenticate after advancing clock so JWT access tokens are valid (do not weaken token expiry).
        st_l_peer, l_peer = self.app.handle(
            "POST",
            "/v1/auth/password/login",
            {},
            {"username": "student_b", "password": "Password123!"},
            "127.0.0.1",
        )
        self.assertEqual(st_l_peer, 200, l_peer)
        fresh_tok_peer = l_peer["accessToken"]
        st_after, after = self.app.handle(
            "GET",
            f"/v1/class-rating/hidden?classScopeHash={scope}",
            {"Authorization": f"Bearer {fresh_tok_peer}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_after, 200)
        self.assertEqual(after["hiddenSlotHashes"], [])
        self.assertNotIn(uid_dev, str(after))

        # Verify student_a lost canHide after PRO expired.
        st_l_a, l_a = self.app.handle(
            "POST",
            "/v1/auth/password/login",
            {},
            {"username": "student_a", "password": "Password123!"},
            "127.0.0.1",
        )
        self.assertEqual(st_l_a, 200, l_a)
        st_a_after, a_after = self.app.handle(
            "GET",
            f"/v1/class-rating/hidden?classScopeHash={scope}",
            {"Authorization": f"Bearer {l_a['accessToken']}"},
            None,
            "127.0.0.1",
        )
        self.assertEqual(st_a_after, 200)
        self.assertFalse(a_after["myHidden"]["canHide"])
        self.assertEqual(a_after["hiddenSlotHashes"], [])


if __name__ == "__main__":
    unittest.main()
