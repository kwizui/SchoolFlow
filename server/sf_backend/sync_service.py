"""
Bidirectional Incremental Synchronization Service for School Flow 1.8.

- Strictly scoped by authenticated `user_id` on EVERY read and write (zero cross-account access).
- Incremental delta sync via monotonic `sync_changes.seq` per user (never uploads full DB on small edits).
- Normalized relational persistence into:
  `user_settings`, `subjects`, `schedules`, `lessons`, `breaks`, `grades`,
  `homework`, `widget_configs`, `chats`, `messages`.
- Conflict resolution: optimistic `clientVersion` + `updatedAt` comparison returning explicit
  SERVER_WINS conflicts when another device saved a newer edit, never silently dropping data.
- Soft-delete tombstones (`deleted_at`) so deletions propagate accurately to all devices.
- Privacy guard: local private AI chats (`mode == 'LOCAL'` with `cloudSyncEnabled == False`)
  are refused unless explicit consent is flagged (`cloudSyncEnabled == True`).
"""

from __future__ import annotations

import json
import time
import uuid
from typing import Any

from .db import DatabaseService, DbConnection

VALID_ENTITY_TYPES = {
    "user_settings",
    "subject",
    "schedule",
    "lesson",
    "break",
    "grade",
    "homework",
    "widget_config",
    "chat",
    "message",
}

MAX_CHANGES_PER_PUSH = 500
MAX_PULL_LIMIT = 500


class SyncError(ValueError):
    def __init__(self, message: str, status_code: int = 400, code: str = "sync_error") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code


class SyncService:
    def __init__(self, db: DatabaseService, clock: Any = time.time) -> None:
        self.db = db
        self._clock = clock

    def _now_ms(self) -> int:
        return int(self._clock() * 1000)

    def get_state(self, user_id: str) -> dict[str, Any]:
        with self.db.read() as conn:
            row = conn.fetchone(
                """
                SELECT
                    (SELECT MAX(seq) FROM sync_changes WHERE user_id = ?) AS max_seq,
                    (SELECT MAX(created_at) FROM sync_changes WHERE user_id = ?) AS last_at,
                    (SELECT COUNT(*) FROM subjects WHERE user_id = ? AND deleted_at IS NULL) AS subjects_cnt,
                    (SELECT COUNT(*) FROM schedules WHERE user_id = ? AND deleted_at IS NULL) AS schedules_cnt,
                    (SELECT COUNT(*) FROM lessons WHERE user_id = ? AND deleted_at IS NULL) AS lessons_cnt,
                    (SELECT COUNT(*) FROM breaks WHERE user_id = ? AND deleted_at IS NULL) AS breaks_cnt,
                    (SELECT COUNT(*) FROM grades WHERE user_id = ? AND deleted_at IS NULL) AS grades_cnt,
                    (SELECT COUNT(*) FROM homework WHERE user_id = ? AND deleted_at IS NULL) AS homework_cnt,
                    (SELECT COUNT(*) FROM widget_configs WHERE user_id = ? AND deleted_at IS NULL) AS widgets_cnt,
                    (SELECT COUNT(*) FROM chats WHERE user_id = ? AND deleted_at IS NULL) AS chats_cnt,
                    (SELECT COUNT(*) FROM messages WHERE user_id = ? AND deleted_at IS NULL) AS messages_cnt,
                    (SELECT COUNT(*) FROM user_settings WHERE user_id = ?) AS settings_cnt
                """,
                (user_id,) * 12,
            ) or {}
        counts = {
            "subjects": int(row.get("subjects_cnt") or 0),
            "schedules": int(row.get("schedules_cnt") or 0),
            "lessons": int(row.get("lessons_cnt") or 0),
            "breaks": int(row.get("breaks_cnt") or 0),
            "grades": int(row.get("grades_cnt") or 0),
            "homework": int(row.get("homework_cnt") or 0),
            "widgetConfigs": int(row.get("widgets_cnt") or 0),
            "chats": int(row.get("chats_cnt") or 0),
            "messages": int(row.get("messages_cnt") or 0),
        }
        has_settings = int(row.get("settings_cnt") or 0) > 0
        return {
            "latestSeq": int(row["max_seq"]) if row.get("max_seq") is not None else 0,
            "lastChangeAtEpochMs": int(row["last_at"]) if row.get("last_at") is not None else 0,
            "hasCloudData": has_settings or any(v > 0 for v in counts.values()),
            "counts": counts,
        }

    def push_changes(
        self,
        user_id: str,
        device_id: str,
        changes: list[dict[str, Any]],
    ) -> dict[str, Any]:
        if not isinstance(changes, list):
            raise SyncError("Поле changes должно быть массивом.", 400, "invalid_changes")
        if len(changes) > MAX_CHANGES_PER_PUSH:
            raise SyncError(f"Превышен лимит изменений за один запрос ({MAX_CHANGES_PER_PUSH}).", 400, "too_many_changes")

        now_ms = self._now_ms()
        applied: list[dict[str, Any]] = []
        conflicts: list[dict[str, Any]] = []
        skipped: list[dict[str, Any]] = []

        with self.db.transaction() as conn:
            self._lock_owner(conn, user_id)
            for item in changes:
                if not isinstance(item, dict):
                    raise SyncError("Каждый элемент changes должен быть JSON-объектом.", 400)
                entity_type = str(item.get("entityType") or "").strip().lower()
                if entity_type not in VALID_ENTITY_TYPES:
                    raise SyncError(f"Неизвестный тип сущности синхронизации: {entity_type}", 400, "invalid_entity_type")
                client_id = str(item.get("entityClientId") or "").strip()[:128]
                if entity_type == "user_settings":
                    client_id = "default"
                if not client_id:
                    raise SyncError("Отсутствует entityClientId.", 400, "missing_client_id")

                op = str(item.get("operation") or "UPSERT").strip().upper()
                if op not in ("UPSERT", "DELETE"):
                    raise SyncError(f"Неподдерживаемая операция: {op}", 400, "invalid_operation")

                mutation_id = item.get("mutationId")
                if mutation_id is not None and (not isinstance(mutation_id, str) or not 1 <= len(mutation_id) <= 128):
                    raise SyncError("Некорректный mutationId.", 400, "invalid_mutation_id")
                if mutation_id:
                    receipt = conn.fetchone(
                        """SELECT seq, entity_type, entity_client_id, operation, version FROM sync_changes
                           WHERE user_id = ? AND device_id = ? AND mutation_id = ?""",
                        (user_id, device_id, mutation_id),
                    )
                    if receipt:
                        if (receipt["entity_type"], receipt["entity_client_id"], receipt["operation"]) != (entity_type, client_id, op):
                            raise SyncError("mutationId уже используется для другого изменения.", 409, "mutation_id_reused")
                        skipped.append({
                            "entityType": entity_type, "entityClientId": client_id, "version": int(receipt["version"]),
                            "seq": int(receipt["seq"]), "reason": "already_applied",
                        })
                        continue

                payload = item.get("payload") if isinstance(item.get("payload"), dict) else {}
                client_version = max(0, int(item.get("clientVersion") or 0))
                client_updated_at = int(item.get("updatedAtEpochMs") or now_ms)
                force_overwrite = bool(item.get("forceOverwrite", False))

                # Privacy guard: refuse private local AI chats unless explicitly consented
                if entity_type == "chat" and op == "UPSERT":
                    mode = str(payload.get("mode") or "CLOUD").upper()
                    if mode == "LOCAL" and not bool(payload.get("cloudSyncEnabled", False)):
                        skipped.append(
                            {
                                "entityType": entity_type,
                                "entityClientId": client_id,
                                "reason": "local_chat_privacy_guard",
                            }
                        )
                        continue

                result = self._apply_single(
                    conn=conn,
                    user_id=user_id,
                    device_id=device_id,
                    entity_type=entity_type,
                    client_id=client_id,
                    operation=op,
                    payload=payload,
                    client_version=client_version,
                    client_updated_at=client_updated_at,
                    force_overwrite=force_overwrite,
                    now_ms=now_ms,
                    mutation_id=mutation_id,
                )
                if result["status"] == "APPLIED":
                    applied.append(result)
                elif result["status"] == "CONFLICT":
                    conflicts.append(result)
                else:
                    skipped.append(result)

            seq_row = conn.fetchone("SELECT MAX(seq) AS max_seq FROM sync_changes WHERE user_id = ?", (user_id,))
            latest_seq = int(seq_row["max_seq"]) if seq_row and seq_row["max_seq"] is not None else 0

        return {
            "latestSeq": latest_seq,
            "applied": applied,
            "conflicts": conflicts,
            "skipped": skipped,
            "serverTimeEpochMs": now_ms,
        }

    def pull_changes(self, user_id: str, since_seq: int = 0, limit: int = 200) -> dict[str, Any]:
        safe_since = max(0, int(since_seq))
        safe_limit = max(1, min(MAX_PULL_LIMIT, int(limit)))
        with self.db.read() as conn:
            max_row = conn.fetchone("SELECT MAX(seq) AS max_seq FROM sync_changes WHERE user_id = ?", (user_id,))
            latest_seq = int(max_row["max_seq"]) if max_row and max_row["max_seq"] is not None else safe_since
            rows = conn.fetchall(
                """
                SELECT seq, entity_type, entity_client_id, operation, version, payload_json, device_id, created_at
                FROM sync_changes
                WHERE user_id = ? AND seq > ? AND seq <= ?
                ORDER BY seq ASC
                LIMIT ?
                """,
                (user_id, safe_since, latest_seq, safe_limit + 1),
            )
            has_more = len(rows) > safe_limit
            page = rows[:safe_limit]

        changes = []
        for r in page:
            try:
                payload = json.loads(r["payload_json"]) if r["payload_json"] else {}
            except Exception:
                payload = {}
            changes.append(
                {
                    "seq": int(r["seq"]),
                    "entityType": r["entity_type"],
                    "entityClientId": r["entity_client_id"],
                    "operation": r["operation"],
                    "version": int(r["version"]),
                    "payload": payload,
                    "deviceId": r["device_id"],
                    "updatedAtEpochMs": int(r["created_at"]),
                }
            )

        next_seq = changes[-1]["seq"] if changes else safe_since
        return {
            "sinceSeq": safe_since,
            "nextSeq": next_seq,
            "latestSeq": latest_seq,
            "hasMore": has_more,
            "changes": changes,
            "serverTimeEpochMs": self._now_ms(),
        }

    def pull_full_snapshot(self, user_id: str) -> dict[str, Any]:
        """Normalized active snapshot across all tables for new-device bootstrap / reinstall restore."""
        with self.db.transaction() as conn:
            self._lock_owner(conn, user_id)
            seq_row = conn.fetchone("SELECT MAX(seq) AS max_seq FROM sync_changes WHERE user_id = ?", (user_id,))
            latest_seq = int(seq_row["max_seq"]) if seq_row and seq_row["max_seq"] is not None else 0
            settings_row = conn.fetchone("SELECT * FROM user_settings WHERE user_id = ?", (user_id,))
            snapshot = {
                "latestSeq": latest_seq,
                "userSettings": self._row_to_payload("user_settings", settings_row) if settings_row else None,
                "subjects": [
                    self._row_to_payload("subject", r)
                    for r in conn.fetchall("SELECT * FROM subjects WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "schedules": [
                    self._row_to_payload("schedule", r)
                    for r in conn.fetchall("SELECT * FROM schedules WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "lessons": [
                    self._row_to_payload("lesson", r)
                    for r in conn.fetchall("SELECT * FROM lessons WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "breaks": [
                    self._row_to_payload("break", r)
                    for r in conn.fetchall("SELECT * FROM breaks WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "grades": [
                    self._row_to_payload("grade", r)
                    for r in conn.fetchall("SELECT * FROM grades WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "homework": [
                    self._row_to_payload("homework", r)
                    for r in conn.fetchall("SELECT * FROM homework WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "widgetConfigs": [
                    self._row_to_payload("widget_config", r)
                    for r in conn.fetchall("SELECT * FROM widget_configs WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "chats": [
                    self._row_to_payload("chat", r)
                    for r in conn.fetchall("SELECT * FROM chats WHERE user_id = ? AND deleted_at IS NULL", (user_id,))
                ],
                "messages": [
                    self._row_to_payload("message", r)
                    for r in conn.fetchall(
                        "SELECT * FROM messages WHERE user_id = ? AND deleted_at IS NULL ORDER BY created_at ASC",
                        (user_id,),
                    )
                ],
                "serverTimeEpochMs": self._now_ms(),
            }
        return snapshot

    @staticmethod
    def _lock_owner(conn: DbConnection, user_id: str) -> None:
        # Keep PostgreSQL sequence allocation and commit order aligned for each account.
        # SQLite already serializes writes via BEGIN IMMEDIATE.
        if conn.dialect == "postgresql":
            conn.fetchone("SELECT id FROM users WHERE id = ? FOR UPDATE", (user_id,))

    def _table_for(self, entity_type: str) -> str:
        return {
            "user_settings": "user_settings",
            "subject": "subjects",
            "schedule": "schedules",
            "lesson": "lessons",
            "break": "breaks",
            "grade": "grades",
            "homework": "homework",
            "widget_config": "widget_configs",
            "chat": "chats",
            "message": "messages",
        }[entity_type]

    def _fetch_existing(self, conn: DbConnection, user_id: str, entity_type: str, client_id: str) -> dict[str, Any] | None:
        table = self._table_for(entity_type)
        if entity_type == "user_settings":
            return conn.fetchone("SELECT * FROM user_settings WHERE user_id = ?", (user_id,))
        return conn.fetchone(f"SELECT * FROM {table} WHERE user_id = ? AND client_id = ?", (user_id, client_id))

    def _apply_single(
        self,
        conn: DbConnection,
        user_id: str,
        device_id: str,
        entity_type: str,
        client_id: str,
        operation: str,
        payload: dict[str, Any],
        client_version: int,
        client_updated_at: int,
        force_overwrite: bool,
        now_ms: int,
        mutation_id: str | None,
    ) -> dict[str, Any]:
        existing = self._fetch_existing(conn, user_id, entity_type, client_id)

        if existing is not None:
            server_version = int(existing["version"])
            server_updated = int(existing["updated_at"])
            # Conflict check: another device updated this record to a higher version (never trust skewed client clocks!)
            if not force_overwrite and client_version < server_version:
                return {
                    "status": "CONFLICT",
                    "resolution": "SERVER_WINS",
                    "entityType": entity_type,
                    "entityClientId": client_id,
                    "serverVersion": server_version,
                    "serverUpdatedAtEpochMs": server_updated,
                    "serverDeleted": existing.get("deleted_at") is not None,
                    "serverPayload": self._row_to_payload(entity_type, existing),
                }
            # Idempotent duplicate guard
            if (
                operation == ("DELETE" if existing.get("deleted_at") is not None else "UPSERT")
                and client_version == server_version
                and client_updated_at == server_updated
            ):
                return {
                    "status": "SKIPPED",
                    "reason": "already_applied",
                    "entityType": entity_type,
                    "entityClientId": client_id,
                    "version": server_version,
                }
            next_version = server_version + 1
        else:
            next_version = max(1, client_version + 1)

        max_allowed_ts = now_ms + 60_000
        effective_updated = now_ms if force_overwrite else min(max(0, client_updated_at), max_allowed_ts)

        if operation == "DELETE":
            if entity_type == "user_settings":
                return {"status": "SKIPPED", "reason": "settings_cannot_delete", "entityType": entity_type, "entityClientId": client_id}
            table = self._table_for(entity_type)
            if existing is not None:
                conn.execute(
                    f"UPDATE {table} SET deleted_at = ?, version = ?, updated_at = ? WHERE user_id = ? AND client_id = ?",
                    (effective_updated, next_version, effective_updated, user_id, client_id),
                )
            else:
                # Record tombstone in sync_changes so other devices converge cleanly
                pass
            normalized_payload: dict[str, Any] = {"clientId": client_id, "deleted": True}
        else:
            normalized_payload = self._upsert_entity(
                conn=conn,
                user_id=user_id,
                entity_type=entity_type,
                client_id=client_id,
                payload=payload,
                version=next_version,
                updated_at=effective_updated,
                exists=existing is not None,
            )

        seq = self._append_sync_change(
            conn=conn,
            user_id=user_id,
            entity_type=entity_type,
            client_id=client_id,
            operation=operation,
            version=next_version,
            payload=normalized_payload,
            device_id=device_id,
            created_at=effective_updated,
            mutation_id=mutation_id,
        )
        return {
            "status": "APPLIED",
            "seq": seq,
            "entityType": entity_type,
            "entityClientId": client_id,
            "operation": operation,
            "version": next_version,
            "updatedAtEpochMs": effective_updated,
        }

    def _append_sync_change(
        self,
        conn: DbConnection,
        user_id: str,
        entity_type: str,
        client_id: str,
        operation: str,
        version: int,
        payload: dict[str, Any],
        device_id: str,
        created_at: int,
        mutation_id: str | None,
    ) -> int:
        encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        if conn.dialect == "postgresql":
            row = conn.fetchone(
                """
                INSERT INTO sync_changes(user_id, entity_type, entity_client_id, operation, version, payload_json, device_id, created_at, mutation_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING seq
                """,
                (user_id, entity_type, client_id, operation, version, encoded, device_id, created_at, mutation_id),
            )
            return int(row["seq"])
        res = conn.execute(
            """
            INSERT INTO sync_changes(user_id, entity_type, entity_client_id, operation, version, payload_json, device_id, created_at, mutation_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (user_id, entity_type, client_id, operation, version, encoded, device_id, created_at, mutation_id),
        )
        return int(res.lastrowid or 0)

    def _upsert_entity(
        self,
        conn: DbConnection,
        user_id: str,
        entity_type: str,
        client_id: str,
        payload: dict[str, Any],
        version: int,
        updated_at: int,
        exists: bool,
    ) -> dict[str, Any]:
        if entity_type == "user_settings":
            study_days = json.dumps(payload.get("studyDays", [1, 2, 3, 4, 5]))
            thresholds = json.dumps(payload.get("thresholds", [1.5, 2.5, 3.5, 4.5]))
            ai_settings = json.dumps(payload.get("aiSettings", {}), ensure_ascii=False)
            extra_config = json.dumps(payload.get("extraConfig", {}), ensure_ascii=False)
            vals = (
                study_days,
                1 if payload.get("weighted", False) else 0,
                1 if payload.get("subjectMean", False) else 0,
                int(payload.get("decimals", 2)),
                thresholds,
                str(payload.get("theme", "AMOLED"))[:32],
                int(payload.get("accent", 0)),
                int(payload.get("glass", 70)),
                1 if payload.get("animations", True) else 0,
                1 if payload.get("haptics", True) else 0,
                int(payload.get("lessonNotice", 0)),
                int(payload.get("breakNotice", 0)),
                1 if payload.get("homeworkNotice", False) else 0,
                str(payload.get("sessionKind", "LESSONS"))[:32],
                ai_settings,
                extra_config,
                version,
                updated_at,
                user_id,
            )
            if exists:
                conn.execute(
                    """
                    UPDATE user_settings
                    SET study_days_json=?, weighted=?, subject_mean=?, decimals=?, thresholds_json=?,
                        theme=?, accent=?, glass=?, animations=?, haptics=?, lesson_notice=?,
                        break_notice=?, homework_notice=?, session_kind=?, ai_settings_json=?,
                        extra_config_json=?, version=?, updated_at=?
                    WHERE user_id=?
                    """,
                    vals,
                )
            else:
                conn.execute(
                    """
                    INSERT INTO user_settings(
                        study_days_json, weighted, subject_mean, decimals, thresholds_json,
                        theme, accent, glass, animations, haptics, lesson_notice,
                        break_notice, homework_notice, session_kind, ai_settings_json,
                        extra_config_json, version, updated_at, user_id
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    vals,
                )
            return self._row_to_payload("user_settings", conn.fetchone("SELECT * FROM user_settings WHERE user_id = ?", (user_id,)))

        if entity_type == "subject":
            name = str(payload.get("name") or "").strip()[:120]
            color = int(payload.get("color", 0))
            icon = str(payload.get("icon") or "book")[:64]
            catalog_id = payload.get("catalogId")
            if exists:
                conn.execute(
                    "UPDATE subjects SET name=?, color=?, icon=?, catalog_id=?, version=?, updated_at=?, deleted_at=NULL WHERE user_id=? AND client_id=?",
                    (name, color, icon, catalog_id, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    "INSERT INTO subjects(id, user_id, client_id, name, color, icon, catalog_id, version, updated_at, deleted_at) VALUES (?,?,?,?,?,?,?,?,?,NULL)",
                    (str(uuid.uuid4()), user_id, client_id, name, color, icon, catalog_id, version, updated_at),
                )

        elif entity_type == "schedule":
            kind = str(payload.get("kind") or "OVERRIDE").upper()[:32]
            epoch_day = payload.get("epochDay")
            end_day = payload.get("endDay")
            day_off = 1 if payload.get("dayOff", False) else 0
            name = str(payload.get("name") or "")[:120]
            parent_id = payload.get("parentClientId")
            meta_json = json.dumps(payload.get("meta", {}), ensure_ascii=False)
            if exists:
                conn.execute(
                    "UPDATE schedules SET kind=?, epoch_day=?, end_day=?, day_off=?, name=?, parent_client_id=?, meta_json=?, version=?, updated_at=?, deleted_at=NULL WHERE user_id=? AND client_id=?",
                    (kind, epoch_day, end_day, day_off, name, parent_id, meta_json, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    "INSERT INTO schedules(id, user_id, client_id, kind, epoch_day, end_day, day_off, name, parent_client_id, meta_json, version, updated_at, deleted_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,NULL)",
                    (str(uuid.uuid4()), user_id, client_id, kind, epoch_day, end_day, day_off, name, parent_id, meta_json, version, updated_at),
                )

        elif entity_type == "lesson":
            subject_cid = str(payload.get("subjectId") or payload.get("subjectClientId") or "")[:128]
            schedule_cid = payload.get("overrideId") or payload.get("scheduleClientId")
            weekday = int(payload.get("weekday", 1))
            position = int(payload.get("position", 1))
            room = str(payload.get("room") or "")[:64]
            teacher = str(payload.get("teacher") or "")[:120]
            notes = str(payload.get("notes") or "")[:1000]
            start_min = payload.get("startMinute")
            end_min = payload.get("endMinute")
            if exists:
                conn.execute(
                    """
                    UPDATE lessons SET subject_client_id=?, schedule_client_id=?, weekday=?, position=?,
                        room=?, teacher=?, notes=?, start_minute=?, end_minute=?, version=?, updated_at=?, deleted_at=NULL
                    WHERE user_id=? AND client_id=?
                    """,
                    (subject_cid, schedule_cid, weekday, position, room, teacher, notes, start_min, end_min, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO lessons(id, user_id, client_id, subject_client_id, schedule_client_id, weekday, position,
                        room, teacher, notes, start_minute, end_minute, version, updated_at, deleted_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                    """,
                    (str(uuid.uuid4()), user_id, client_id, subject_cid, schedule_cid, weekday, position, room, teacher, notes, start_min, end_min, version, updated_at),
                )

        elif entity_type == "break":
            lesson_cid = str(payload.get("lessonClientId") or payload.get("lessonId") or "")[:128]
            start_min = int(payload.get("startMinute", 0))
            end_min = int(payload.get("endMinute", 0))
            duration = int(payload.get("durationMinutes", max(0, end_min - start_min)))
            if exists:
                conn.execute(
                    "UPDATE breaks SET lesson_client_id=?, start_minute=?, end_minute=?, duration_minutes=?, version=?, updated_at=?, deleted_at=NULL WHERE user_id=? AND client_id=?",
                    (lesson_cid, start_min, end_min, duration, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    "INSERT INTO breaks(id, user_id, client_id, lesson_client_id, start_minute, end_minute, duration_minutes, version, updated_at, deleted_at) VALUES (?,?,?,?,?,?,?,?,?,NULL)",
                    (str(uuid.uuid4()), user_id, client_id, lesson_cid, start_min, end_min, duration, version, updated_at),
                )

        elif entity_type == "grade":
            import math
            subject_cid = str(payload.get("subjectId") or payload.get("subjectClientId") or "")[:128]
            raw_val = int(payload.get("value", 5))
            value = raw_val if 0 <= raw_val <= 5 else 0
            raw_weight = float(payload.get("weight", 1.0))
            weight = raw_weight if (math.isfinite(raw_weight) and raw_weight > 0.0) else 1.0
            weight = min(weight, 100.0)
            type_id = str(payload.get("typeId") or "answer")[:64]
            epoch_day = int(payload.get("epochDay", 0))
            comment = str(payload.get("comment") or "")[:4000]
            lesson_cid = payload.get("lessonId") or payload.get("lessonClientId")
            created_at = int(payload.get("createdAt", updated_at))
            if exists:
                conn.execute(
                    """
                    UPDATE grades SET subject_client_id=?, value=?, weight=?, type_id=?, epoch_day=?,
                        comment=?, lesson_client_id=?, created_at=?, version=?, updated_at=?, deleted_at=NULL
                    WHERE user_id=? AND client_id=?
                    """,
                    (subject_cid, value, weight, type_id, epoch_day, comment, lesson_cid, created_at, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO grades(id, user_id, client_id, subject_client_id, value, weight, type_id, epoch_day,
                        comment, lesson_client_id, created_at, version, updated_at, deleted_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                    """,
                    (str(uuid.uuid4()), user_id, client_id, subject_cid, value, weight, type_id, epoch_day, comment, lesson_cid, created_at, version, updated_at),
                )

        elif entity_type == "homework":
            subject_cid = str(payload.get("subjectId") or payload.get("subjectClientId") or "")[:128]
            title = str(payload.get("title") or "")[:300]
            text = str(payload.get("text") or "")[:4000]
            due_day = int(payload.get("dueDay", 0))
            priority = str(payload.get("priority") or "NORMAL")[:16]
            notes = str(payload.get("notes") or "")[:2000]
            done = 1 if payload.get("done", False) else 0
            status = str(payload.get("status") or ("DONE" if done else "NOT_STARTED"))[:32]
            archived = 1 if payload.get("archived", False) else 0
            subtasks_json = payload.get("subtasksJson") if isinstance(payload.get("subtasksJson"), str) else json.dumps(payload.get("subtasks", []), ensure_ascii=False)
            attachments_json = payload.get("attachmentsJson") if isinstance(payload.get("attachmentsJson"), str) else json.dumps(payload.get("attachments", []), ensure_ascii=False)
            created_at = int(payload.get("createdAt", updated_at))
            if exists:
                conn.execute(
                    """
                    UPDATE homework SET subject_client_id=?, title=?, text=?, due_day=?, priority=?, notes=?,
                        done=?, status=?, archived=?, subtasks_json=?, attachments_json=?, created_at=?,
                        version=?, updated_at=?, deleted_at=NULL
                    WHERE user_id=? AND client_id=?
                    """,
                    (subject_cid, title, text, due_day, priority, notes, done, status, archived, subtasks_json, attachments_json, created_at, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO homework(id, user_id, client_id, subject_client_id, title, text, due_day, priority, notes,
                        done, status, archived, subtasks_json, attachments_json, created_at, version, updated_at, deleted_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                    """,
                    (str(uuid.uuid4()), user_id, client_id, subject_cid, title, text, due_day, priority, notes, done, status, archived, subtasks_json, attachments_json, created_at, version, updated_at),
                )

        elif entity_type == "widget_config":
            scope = str(payload.get("scope") or "KIND").upper()[:32]
            widget_kind = payload.get("widgetKind")
            name = str(payload.get("name") or "")[:120]
            favorite = 1 if payload.get("favorite", False) else 0
            style_raw = payload.get("styleJson")
            style_json = style_raw if isinstance(style_raw, str) else json.dumps(payload.get("style", {}), ensure_ascii=False)
            if exists:
                conn.execute(
                    "UPDATE widget_configs SET scope=?, widget_kind=?, name=?, favorite=?, style_json=?, version=?, updated_at=?, deleted_at=NULL WHERE user_id=? AND client_id=?",
                    (scope, widget_kind, name, favorite, style_json, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    "INSERT INTO widget_configs(id, user_id, client_id, scope, widget_kind, name, favorite, style_json, version, updated_at, deleted_at) VALUES (?,?,?,?,?,?,?,?,?,?,NULL)",
                    (str(uuid.uuid4()), user_id, client_id, scope, widget_kind, name, favorite, style_json, version, updated_at),
                )

        elif entity_type == "chat":
            title = str(payload.get("title") or "Новый чат")[:200]
            mode = str(payload.get("mode") or "CLOUD").upper()[:16]
            model_id = str(payload.get("modelId") or "auto")[:80]
            reasoning = str(payload.get("reasoningLevel") or "HIGH")[:32]
            task_id = payload.get("taskId")
            cloud_sync = 1 if payload.get("cloudSyncEnabled", mode == "CLOUD") else 0
            created_at = int(payload.get("createdAt", updated_at))
            if exists:
                conn.execute(
                    """
                    UPDATE chats SET title=?, mode=?, model_id=?, reasoning_level=?, task_id=?,
                        cloud_sync_enabled=?, created_at=?, version=?, updated_at=?, deleted_at=NULL
                    WHERE user_id=? AND client_id=?
                    """,
                    (title, mode, model_id, reasoning, task_id, cloud_sync, created_at, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO chats(id, user_id, client_id, title, mode, model_id, reasoning_level, task_id,
                        cloud_sync_enabled, created_at, version, updated_at, deleted_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                    """,
                    (str(uuid.uuid4()), user_id, client_id, title, mode, model_id, reasoning, task_id, cloud_sync, created_at, version, updated_at),
                )

        elif entity_type == "message":
            chat_cid = str(payload.get("chatClientId") or payload.get("sessionId") or "")[:128]
            role = str(payload.get("role") or "user")[:32]
            content = str(payload.get("content") or "")[:64000]
            author_label = str(payload.get("authorLabel") or "")[:80]
            attachments_json = payload.get("attachmentsJson") if isinstance(payload.get("attachmentsJson"), str) else json.dumps(payload.get("attachments", []), ensure_ascii=False)
            in_tok = int(payload.get("inputTokens", 0))
            out_tok = int(payload.get("outputTokens", 0))
            created_at = int(payload.get("createdAt", updated_at))
            if exists:
                conn.execute(
                    """
                    UPDATE messages SET chat_client_id=?, role=?, content=?, author_label=?, attachments_json=?,
                        input_tokens=?, output_tokens=?, created_at=?, version=?, updated_at=?, deleted_at=NULL
                    WHERE user_id=? AND client_id=?
                    """,
                    (chat_cid, role, content, author_label, attachments_json, in_tok, out_tok, created_at, version, updated_at, user_id, client_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO messages(id, user_id, client_id, chat_client_id, role, content, author_label, attachments_json,
                        input_tokens, output_tokens, created_at, version, updated_at, deleted_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                    """,
                    (str(uuid.uuid4()), user_id, client_id, chat_cid, role, content, author_label, attachments_json, in_tok, out_tok, created_at, version, updated_at),
                )

        row = self._fetch_existing(conn, user_id, entity_type, client_id)
        return self._row_to_payload(entity_type, row)

    def _row_to_payload(self, entity_type: str, row: dict[str, Any] | None) -> dict[str, Any]:
        if not row:
            return {}
        if entity_type == "user_settings":
            return {
                "studyDays": json.loads(row["study_days_json"]),
                "weighted": bool(row["weighted"]),
                "subjectMean": bool(row["subject_mean"]),
                "decimals": int(row["decimals"]),
                "thresholds": json.loads(row["thresholds_json"]),
                "theme": row["theme"],
                "accent": int(row["accent"]),
                "glass": int(row["glass"]),
                "animations": bool(row["animations"]),
                "haptics": bool(row["haptics"]),
                "lessonNotice": int(row["lesson_notice"]),
                "breakNotice": int(row["break_notice"]),
                "homeworkNotice": bool(row["homework_notice"]),
                "sessionKind": row["session_kind"],
                "aiSettings": json.loads(row["ai_settings_json"]),
                "extraConfig": json.loads(row["extra_config_json"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "subject":
            return {
                "clientId": row["client_id"],
                "name": row["name"],
                "color": int(row["color"]),
                "icon": row["icon"],
                "catalogId": row["catalog_id"],
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "schedule":
            return {
                "clientId": row["client_id"],
                "kind": row["kind"],
                "epochDay": row["epoch_day"],
                "endDay": row["end_day"],
                "dayOff": bool(row["day_off"]),
                "name": row["name"],
                "parentClientId": row["parent_client_id"],
                "meta": json.loads(row["meta_json"] or "{}"),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "lesson":
            return {
                "clientId": row["client_id"],
                "subjectId": row["subject_client_id"],
                "overrideId": row["schedule_client_id"],
                "weekday": int(row["weekday"]),
                "position": int(row["position"]),
                "room": row["room"],
                "teacher": row["teacher"],
                "notes": row["notes"],
                "startMinute": row["start_minute"],
                "endMinute": row["end_minute"],
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "break":
            return {
                "clientId": row["client_id"],
                "lessonClientId": row["lesson_client_id"],
                "startMinute": int(row["start_minute"]),
                "endMinute": int(row["end_minute"]),
                "durationMinutes": int(row["duration_minutes"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "grade":
            return {
                "clientId": row["client_id"],
                "subjectId": row["subject_client_id"],
                "value": int(row["value"]),
                "weight": float(row["weight"]),
                "typeId": row["type_id"],
                "epochDay": int(row["epoch_day"]),
                "comment": row["comment"],
                "lessonId": row["lesson_client_id"],
                "createdAt": int(row["created_at"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "homework":
            return {
                "clientId": row["client_id"],
                "subjectId": row["subject_client_id"],
                "title": row["title"],
                "text": row["text"],
                "dueDay": int(row["due_day"]),
                "priority": row["priority"],
                "notes": row["notes"],
                "done": bool(row["done"]),
                "status": row["status"],
                "archived": bool(row["archived"]),
                "subtasksJson": row["subtasks_json"],
                "attachmentsJson": row["attachments_json"],
                "createdAt": int(row["created_at"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "widget_config":
            return {
                "clientId": row["client_id"],
                "scope": row["scope"],
                "widgetKind": row["widget_kind"],
                "name": row["name"],
                "favorite": bool(row["favorite"]),
                "styleJson": row["style_json"],
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "chat":
            return {
                "clientId": row["client_id"],
                "title": row["title"],
                "mode": row["mode"],
                "modelId": row["model_id"],
                "reasoningLevel": row["reasoning_level"],
                "taskId": row["task_id"],
                "cloudSyncEnabled": bool(row["cloud_sync_enabled"]),
                "createdAt": int(row["created_at"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        if entity_type == "message":
            return {
                "clientId": row["client_id"],
                "sessionId": row["chat_client_id"],
                "role": row["role"],
                "content": row["content"],
                "authorLabel": row["author_label"],
                "attachmentsJson": row["attachments_json"],
                "inputTokens": int(row["input_tokens"]),
                "outputTokens": int(row["output_tokens"]),
                "createdAt": int(row["created_at"]),
                "version": int(row["version"]),
                "updatedAtEpochMs": int(row["updated_at"]),
            }
        return {}
