"""Skull Flow / SchoolFlow backend tests: versioned ЦДЗ system prompt & sync DB query count."""

from __future__ import annotations

import json
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parent
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import schoolflow_server as sf
from sf_backend.db import DatabaseService, DbConnection
from sf_backend.sync_service import SyncService


class Release239BackendTests(unittest.TestCase):
    def test_server_version_is_281_alpha(self) -> None:
        self.assertEqual(sf.SERVER_VERSION, "2.9.2-beta")

    def test_cdz_prompt_is_versioned_and_strictly_separated_from_regular_chat(self) -> None:
        version, prompt = sf.get_cdz_system_prompt()
        self.assertEqual(version, "cdz-v2")
        self.assertIn("Skull Flow AI", prompt)
        self.assertIn("Не подменяй предоставленные варианты ответов", prompt)
        self.assertIn("не выдумывай отсутствующие данные", prompt)
        self.assertIn("Если общие знания противоречат формулировке задания", prompt)
        self.assertIn("При недостатке данных честно укажи", prompt)

        regular_body = json.dumps(
            {
                "contents": [{"role": "user", "parts": [{"text": "Привет!"}]}],
                "systemInstruction": {"parts": [{"text": "Regular chat prompt"}]},
                "generationConfig": {"thinkingConfig": {"thinkingLevel": "low"}},
            },
            ensure_ascii=False,
        ).encode("utf-8")

        chat_out, chat_ver = sf._normalize_gemini_gateway_body(regular_body, task_kind="chat")
        self.assertIsNone(chat_ver)
        chat_parsed = json.loads(chat_out.decode("utf-8"))
        self.assertEqual(chat_parsed["systemInstruction"]["parts"][0]["text"], "Regular chat prompt")
        self.assertEqual(chat_parsed["generationConfig"]["thinkingConfig"]["thinkingLevel"], "LOW")

        for kind in ("cdz", "cdz_solve", "cdz_recheck", "cdz_hint"):
            cdz_out, cdz_ver = sf._normalize_gemini_gateway_body(regular_body, task_kind=kind)
            self.assertEqual(cdz_ver, "cdz-v2")
            cdz_text = json.loads(cdz_out.decode("utf-8"))["systemInstruction"]["parts"][0]["text"]
            self.assertTrue(cdz_text.startswith(prompt))
            self.assertIn("Regular chat prompt", cdz_text)

    def test_cdz_prompt_can_be_overridden_via_env_file_without_rebuild(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "cdz_prompt.txt"
            p.write_text("Обновлённый образовательный промпт ЦДЗ v2.", encoding="utf-8")
            with mock.patch.object(sf, "CDZ_SYSTEM_PROMPT_FILE", str(p)), mock.patch.object(
                sf, "CDZ_SYSTEM_PROMPT_VERSION", "cdz-v2"
            ):
                ver, text = sf.get_cdz_system_prompt()
                self.assertEqual(ver, "cdz-v2")
                self.assertEqual(text, "Обновлённый образовательный промпт ЦДЗ v2.")

    def test_sync_state_query_count_is_bounded(self) -> None:
        counter = {"n": 0}
        orig_exec = DbConnection.execute

        def w_exec(conn, sql, params=()):
            counter["n"] += 1
            return orig_exec(conn, sql, params)

        with tempfile.TemporaryDirectory() as td:
            db = DatabaseService(sqlite_path=Path(td) / "q.db")
            sync = SyncService(db)
            now = int(time.time() * 1000)
            with db.transaction() as conn:
                conn.execute(
                    "INSERT INTO users(id, email, display_name, created_at, updated_at) VALUES (?,?,?,?,?)",
                    ("u0", "alice@test.local", "User alice", now, now),
                )
            with mock.patch.object(DbConnection, "execute", w_exec):
                counter["n"] = 0
                state = sync.get_state("u0")
                self.assertEqual(state["latestSeq"], 0)
                self.assertLessEqual(counter["n"], 2)


if __name__ == "__main__":
    unittest.main()
