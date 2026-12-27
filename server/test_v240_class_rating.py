"""Tests for opt-in Skull Flow named class rating (2.4.0-alpha, schema v9)."""
from __future__ import annotations

import hashlib
import tempfile
import unittest
from pathlib import Path

from sf_backend.class_rating_service import ClassRatingError, ClassRatingService
from sf_backend.db import DatabaseService


def _scope(seed: str) -> str:
    return hashlib.sha256(seed.encode("utf-8")).hexdigest()


class TestV240ClassRating(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.db = DatabaseService(sqlite_path=Path(self._tmp.name) / "test.db")
        with self.db.transaction() as conn:
            for uid in ("u1", "u2", "u3"):
                conn.execute(
                    "INSERT INTO users(id, email, display_name, created_at, updated_at) VALUES (?, ?, ?, 1, 1)",
                    (uid, f"{uid}@example.com", f"User {uid}"),
                )
        self.service = ClassRatingService(self.db, clock=lambda: 1700000000.0)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_schema_version_is_9_and_default_opt_in_is_off(self) -> None:
        self.assertGreaterEqual(self.db.schema_version(), 9)
        res = self.service.get_rating("u1", _scope("mesh|1001"), "all", "year")
        self.assertFalse(res["optIn"]["enabled"])
        self.assertEqual(res["entries"], [])

    def test_opt_in_isolation_ties_sorting_and_withdrawal(self) -> None:
        scope_a = _scope("mesh|1001")
        scope_b = _scope("mesh|2002")

        self.service.upsert_entry(
            "u1",
            {
                "classScopeHash": scope_a,
                "subjectKey": "all",
                "periodKey": "year",
                "displayName": "Анна",
                "rankPlace": 1,
                "averageMark": 4.85,
                "rankStatus": "up",
            },
        )
        self.service.upsert_entry(
            "u2",
            {
                "classScopeHash": scope_a,
                "subjectKey": "all",
                "periodKey": "year",
                "displayName": "Борис",
                "rankPlace": 1,
                "averageMark": 4.85,
                "rankStatus": "stable",
            },
        )
        self.service.upsert_entry(
            "u3",
            {
                "classScopeHash": scope_b,
                "subjectKey": "all",
                "periodKey": "year",
                "displayName": "Вера",
                "rankPlace": 1,
                "averageMark": 5.0,
                "rankStatus": "up",
            },
        )

        # Class A sees only opted-in Class A users, sorted deterministically on ties.
        res_a = self.service.get_rating("u1", scope_a, "all", "year")
        self.assertTrue(res_a["optIn"]["enabled"])
        self.assertEqual([e["displayName"] for e in res_a["entries"]], ["Анна", "Борис"])
        self.assertTrue(res_a["entries"][0]["isCurrentUser"])
        self.assertFalse(res_a["entries"][1]["isCurrentUser"])

        # Cross-class lookup by u3 into scope_a must return empty entries.
        cross = self.service.get_rating("u3", scope_a, "all", "year")
        self.assertFalse(cross["optIn"]["enabled"])
        self.assertEqual(cross["entries"], [])

        # Withdrawal removes u2 immediately.
        self.service.withdraw("u2")
        after = self.service.get_rating("u1", scope_a, "all", "year")
        self.assertEqual([e["displayName"] for e in after["entries"]], ["Анна"])

    def test_validation_rejects_bad_hash_non_https_avatar_and_out_of_range_mark(self) -> None:
        with self.assertRaises(ClassRatingError):
            self.service.upsert_entry("u1", {"classScopeHash": "not-a-hash", "displayName": "Test"})
        with self.assertRaises(ClassRatingError):
            self.service.upsert_entry(
                "u1",
                {
                    "classScopeHash": _scope("mesh|1"),
                    "displayName": "Test",
                    "avatarUrl": "http://insecure.example/a.png",
                },
            )
        with self.assertRaises(ClassRatingError):
            self.service.upsert_entry(
                "u1",
                {
                    "classScopeHash": _scope("mesh|1"),
                    "displayName": "Test",
                    "averageMark": 6.0,
                },
            )


if __name__ == "__main__":
    unittest.main()
