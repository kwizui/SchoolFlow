"""Skull Flow 2.3.10 Alpha backend tests: cdz-v2 prompt and /v1/cdz/verify contract verifier."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import schoolflow_server as sf
from sf_backend.cdz_verifier import verify_cdz_answer_payload


class Release2310BackendTests(unittest.TestCase):
    def test_version_and_prompt_v2(self) -> None:
        self.assertEqual(sf.SERVER_VERSION, "2.9.0-beta")
        ver, prompt = sf.get_cdz_system_prompt()
        self.assertEqual(ver, "cdz-v2")
        self.assertIn("одного объяснения недостаточно", prompt)
        self.assertIn("соответствие", prompt)

    def test_matching_requires_structured_pairs_not_prose_only(self) -> None:
        q = {
            "type": "MATCHING",
            "matchingSources": [{"id": "l1", "text": "Third Conditional"}, {"id": "l2", "text": "Second Conditional"}],
            "matchingTargets": [{"id": "r1", "text": "If I had known"}, {"id": "r2", "text": "If I knew"}],
        }
        prose_only = verify_cdz_answer_payload({
            "question": q,
            "answer": {"kind": "empty"},
            "explanation": "Third Conditional относится к прошлому.",
            "recheckAgrees": True,
        })
        self.assertFalse(prose_only["formatValid"])
        self.assertEqual(prose_only["status"], "FAILED")
        self.assertFalse(prose_only["guaranteedCorrect"])
        self.assertNotIn("маппинг", prose_only["summary"].lower())

        partial = verify_cdz_answer_payload({
            "question": q,
            "answer": {"kind": "matching", "pairs": {"l1": "r1"}},
            "explanation": "ok",
            "recheckAgrees": True,
        })
        self.assertFalse(partial["formatValid"])
        self.assertEqual(partial["status"], "FAILED")

        complete = verify_cdz_answer_payload({
            "question": q,
            "answer": {"kind": "matching", "pairs": {"l1": "r1", "l2": "r2"}},
            "explanation": "Верные пары.",
            "recheckAgrees": True,
        })
        self.assertTrue(complete["formatValid"])
        self.assertEqual(complete["status"], "COMPLETED")
        self.assertFalse(complete["guaranteedCorrect"])

        disagreed = verify_cdz_answer_payload({
            "question": q,
            "answer": {"kind": "matching", "pairs": {"l1": "r1", "l2": "r2"}},
            "explanation": "Верные пары.",
            "recheckAgrees": False,
            "recheckIssue": "Проверьте вторую пару.",
        })
        self.assertTrue(disagreed["formatValid"])
        self.assertEqual(disagreed["status"], "NEEDS_REVIEW")
        self.assertIn("Проверьте вторую пару.", disagreed["issues"])

    def test_choice_ordering_blanks_and_numeric_contracts(self) -> None:
        bad_single = verify_cdz_answer_payload({
            "question": {"type": "SINGLE_CHOICE", "options": [{"id": "a"}, {"id": "b"}]},
            "answer": {"kind": "single", "optionId": "fake"},
            "recheckAgrees": True,
        })
        self.assertEqual(bad_single["status"], "FAILED")

        bad_order = verify_cdz_answer_payload({
            "question": {"type": "ORDERING", "orderingItems": [{"id": "1"}, {"id": "2"}]},
            "answer": {"kind": "ordering", "orderedIds": ["1", "1"]},
            "recheckAgrees": True,
        })
        self.assertEqual(bad_order["status"], "FAILED")

        bad_blank = verify_cdz_answer_payload({
            "question": {"type": "INLINE_CHOICE", "blankSlots": [{"id": "s1", "choiceIds": ["c1", "c2"]}]},
            "answer": {"kind": "blanks", "values": {"s1": "bad"}},
            "recheckAgrees": True,
        })
        self.assertEqual(bad_blank["status"], "FAILED")

        ok_num = verify_cdz_answer_payload({
            "question": {"type": "NUMERIC_INPUT"},
            "answer": {"kind": "numeric", "rawValue": "3,5"},
            "recheckAgrees": True,
        })
        self.assertEqual(ok_num["status"], "COMPLETED")


if __name__ == "__main__":
    unittest.main()
