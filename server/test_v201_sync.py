"""First-device sync, restart idempotency, and schema 7 compatibility."""
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

from sf_backend import db
from sf_backend.v18_router import V18Application


class FirstCloudSyncTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "sync.sqlite"
        self.secret = "local-sync-regression-test"

    def boot(self):
        self.app = V18Application(sqlite_path=self.path, token_secret=self.secret)

    def req(self, method, uri, data=None, token=None, status=200):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        code, result = self.app.handle(method, uri, headers, data, "127.0.0.1")
        self.assertEqual(status, code, result)
        return result

    def register(self):
        return self.req("POST", "/v1/auth/register-account", {
            "username": "firstsync201",
            "password": "FakeCloudTest42!x",
            "passwordConfirm": "FakeCloudTest42!x",
            "displayName": "Cloud sync test",
            "device": {"deviceId": "first-device"},
        })

    @staticmethod
    def changes():
        payloads = (
            ("subject", "local-math", {"name": "Алгебра"}),
            ("lesson", "local-lesson", {"subjectId": "local-math", "weekday": 1, "position": 1,
                                       "startMinute": 480, "endMinute": 525}),
            ("grade", "local-grade", {"subjectId": "local-math", "lessonId": "local-lesson", "epochDay": 20801,
                                    "value": 5, "typeId": "answer", "weight": 1.0}),
        )
        return [{"entityType": kind, "entityClientId": entity_id, "operation": "UPSERT",
                 "payload": payload, "mutationId": str(uuid.uuid4()), "clientVersion": 0}
                for kind, entity_id, payload in payloads]

    def test_new_account_upload_replayed_after_restart_and_restored_on_another_device(self):
        self.boot()
        auth = self.register()
        self.assertTrue(auth["isNewAccount"])
        self.assertFalse(auth["sync"]["hasCloudData"])
        token = auth["accessToken"]
        self.assertEqual(0, self.req("GET", "/v1/sync/state", token=token)["latestSeq"])
        empty = self.req("GET", "/v1/sync/snapshot", token=token)
        self.assertEqual([], empty["lessons"])
        self.assertEqual([], empty["grades"])

        changes = self.changes()
        request = {"deviceId": "first-device", "changes": changes}
        first = self.req("POST", "/v1/sync/push", request, token=token)
        self.assertEqual(3, len(first["applied"]))

        self.boot()
        refreshed = self.req("POST", "/v1/auth/refresh", {"refreshToken": auth["refreshToken"]})
        token = refreshed["accessToken"]
        again = self.req("POST", "/v1/sync/push", request, token=token)
        self.assertEqual([], again["applied"])
        self.assertEqual(3, len(again["skipped"]))
        self.assertEqual(first["latestSeq"], again["latestSeq"])

        reused = dict(changes[0], entityClientId="different-subject")
        self.req("POST", "/v1/sync/push", {"deviceId": "first-device", "changes": [reused]}, token=token, status=409)
        login = self.req("POST", "/v1/auth/password/login", {
            "login": "firstsync201", "password": "FakeCloudTest42!x", "device": {"deviceId": "new-device"},
        })
        self.assertTrue(login["sync"]["hasCloudData"])
        snapshot = self.req("GET", "/v1/sync/snapshot", token=login["accessToken"])
        self.assertEqual(["local-lesson"], [lesson["clientId"] for lesson in snapshot["lessons"]])
        self.assertEqual(["local-grade"], [grade["clientId"] for grade in snapshot["grades"]])
        self.assertEqual("local-lesson", snapshot["grades"][0]["lessonId"])

        cursor = 0
        for expected in changes:
            page = self.req("GET", f"/v1/sync/pull?sinceSeq={cursor}&limit=1", token=login["accessToken"])
            self.assertGreater(page["nextSeq"], cursor)
            self.assertEqual(expected["entityClientId"], page["changes"][0]["entityClientId"])
            cursor = page["nextSeq"]
        self.assertFalse(page["hasMore"])
        empty = self.req("GET", f"/v1/sync/pull?sinceSeq={cursor}&limit=1", token=token)
        self.assertEqual(cursor, empty["nextSeq"])
        self.assertEqual([], empty["changes"])

    def test_v7_database_and_legacy_requests_survive_additive_migration(self):
        with patch.object(db, "MIGRATIONS", [m for m in db.MIGRATIONS if m[0] <= 7]):
            self.boot()
            auth = self.register()
            with self.app.db.transaction() as conn:
                conn.execute("""INSERT INTO sync_changes(user_id, entity_type, entity_client_id, operation, version,
                             payload_json, device_id, created_at) VALUES (?, 'subject', 'old', 'UPSERT', 1, '{}', 'old', 1)""",
                             (auth["user"]["id"],))
            self.assertEqual(7, self.app.db.schema_version())
        self.boot()
        self.assertGreaterEqual(self.app.db.schema_version(), 10)
        token = auth["accessToken"]
        self.assertEqual("old", self.req("GET", "/v1/sync/pull", token=token)["changes"][0]["entityClientId"])
        legacy = self.changes()[0]
        del legacy["mutationId"]
        self.assertEqual(1, len(self.req("POST", "/v1/sync/push", {
            "deviceId": "legacy", "changes": [legacy],
        }, token=token)["applied"]))


if __name__ == "__main__":
    unittest.main()
