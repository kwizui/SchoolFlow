"""Class rating & privacy-shield service (2.6.2-alpha).

Strict privacy model:
- No classmate names, raw МЭШ GUIDs, or classmate grades are ever accepted or stored on the VPS.
- Users with an active `PRO`+ paid subscription (`PRO`, `ULTRA`, `LIFETIME`) or a server-verified
  `DEVELOPER` key can register an opaque salted SHA-256 `hiddenSlotHash` for their own class scope
  so other Skull Flow clients render them as «Скрыт» instead of deanonymizing their slot.
- Opt-in entries remain strictly isolated per `classScopeHash` and exclude hidden users.
"""
from __future__ import annotations

import math
import re
import time
from typing import Any

from .db import DatabaseService
from .subscription_service import TIER_RANK, SubscriptionService

_HASH_RE = re.compile(r"^[0-9a-f]{32,64}$")
_SLOT_HASH_RE = re.compile(r"^[0-9a-f]{64}$")
_SUBJECT_KEY_RE = re.compile(r"^[A-Za-z0-9:_-]{1,64}$")
_ALLOWED_PERIODS = frozenset({"year", "semester", "month"})
_ALLOWED_STATUSES = frozenset({"up", "down", "stable"})
HIDE_RATING_MIN_TIER = "PRO"
HIDE_RATING_MIN_RANK = TIER_RANK[HIDE_RATING_MIN_TIER]


class ClassRatingError(Exception):
    def __init__(self, code: str, message: str, status_code: int = 400) -> None:
        super().__init__(message)
        self.code = code
        self.status_code = status_code


class ClassRatingService:
    def __init__(
        self,
        db: DatabaseService,
        clock: Any = time.time,
        subscriptions: SubscriptionService | None = None,
    ) -> None:
        self.db = db
        self._clock = clock
        self.subscriptions = subscriptions

    def _now_ms(self) -> int:
        return int(float(self._clock()) * 1000)

    def _validate_hash(self, raw: str) -> str:
        val = (raw or "").strip().lower()
        if not _HASH_RE.match(val):
            raise ClassRatingError("invalid_class_scope", "Invalid class scope hash.", 400)
        return val

    def _validate_slot_hash(self, raw: str) -> str:
        val = (raw or "").strip().lower()
        if not _SLOT_HASH_RE.match(val):
            raise ClassRatingError("invalid_hidden_slot_hash", "Invalid hidden slot hash.", 400)
        return val

    def _is_verified_developer_key(self, conn: Any, user_id: str) -> bool:
        now_ms = self._now_ms()
        dev_key = conn.fetchone(
            """
            SELECT id FROM developer_keys
            WHERE activated_by_user_id = ? AND active = 1 AND revoked = 0
              AND (expires_at IS NULL OR expires_at > ?)
            LIMIT 1
            """,
            (user_id, now_ms),
        )
        return dev_key is not None

    def _can_hide_rating(self, conn: Any, user_id: str) -> tuple[bool, str]:
        """Server-authoritative entitlement check: requires Pro+ or active Developer key."""
        if self._is_verified_developer_key(conn, user_id):
            return True, "DEVELOPER"
        if self.subscriptions is not None:
            ent = self.subscriptions.reconcile_entitlements(conn, user_id)
            tier = str(ent.get("tier") or "FREE").upper()
            can_hide = bool(ent.get("developerKeyActive")) or TIER_RANK.get(tier, 0) >= HIDE_RATING_MIN_RANK
            return can_hide, tier
        user = conn.fetchone("SELECT tier FROM users WHERE id = ?", (user_id,))
        tier = str(user["tier"] or "FREE").upper() if user else "FREE"
        return TIER_RANK.get(tier, 0) >= HIDE_RATING_MIN_RANK, tier

    def _validate_subject_key(self, raw: str) -> str:
        val = (raw or "all").strip()
        if not _SUBJECT_KEY_RE.match(val):
            raise ClassRatingError("invalid_subject_key", "Invalid subject key.", 400)
        return val

    def _validate_period_key(self, raw: str) -> str:
        val = (raw or "year").strip().lower()
        if val not in _ALLOWED_PERIODS:
            raise ClassRatingError("invalid_period_key", "Unsupported period key.", 400)
        return val

    def _validate_avatar_url(self, raw: str) -> str:
        val = (raw or "").strip()
        if not val:
            return ""
        if len(val) > 320 or not val.lower().startswith("https://"):
            raise ClassRatingError("invalid_avatar_url", "Avatar URL must use https://.", 400)
        return val

    def get_hidden_slots(self, user_id: str, class_scope_hash: str) -> dict[str, Any]:
        scope = self._validate_hash(class_scope_hash)
        with self.db.transaction() as conn:
            viewer_is_dev = self._is_verified_developer_key(conn, user_id)
            can_hide, my_tier = self._can_hide_rating(conn, user_id)
            mine = conn.fetchone(
                "SELECT class_scope_hash, enabled, updated_at FROM class_rating_hidden_slots WHERE user_id = ?",
                (user_id,),
            )
            my_enabled = bool(
                mine
                and int(mine["enabled"] or 0) == 1
                and mine["class_scope_hash"] == scope
                and can_hide
            )
            rows = conn.fetchall(
                """
                SELECT user_id, hidden_slot_hash
                FROM class_rating_hidden_slots
                WHERE class_scope_hash = ? AND enabled = 1
                """,
                (scope,),
            )
            hidden_hashes: list[str] = []
            dev_revealed_hashes: list[str] = []
            for row in rows:
                target_uid = str(row["user_id"])
                slot_hash = str(row["hidden_slot_hash"])
                eligible, target_tier = self._can_hide_rating(conn, target_uid)
                if not eligible:
                    continue
                # Verified Developer key holders can still see classmates hidden via paid subscriptions (Pro/Ultra/Lifetime).
                if viewer_is_dev and target_uid != user_id and target_tier != "DEVELOPER":
                    dev_revealed_hashes.append(slot_hash)
                else:
                    hidden_hashes.append(slot_hash)
        return {
            "hiddenSlotHashes": sorted(set(hidden_hashes)),
            "developerRevealedSlotHashes": sorted(set(dev_revealed_hashes)),
            "viewerIsDeveloper": viewer_is_dev,
            "myHidden": {
                "enabled": my_enabled,
                "canHide": can_hide,
                "tier": my_tier,
                "updatedAtMs": int(mine["updated_at"] or 0) if my_enabled and mine else 0,
            },
        }

    def set_hidden(self, user_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        scope = self._validate_hash(str(payload.get("classScopeHash") or ""))
        want_hidden = bool(payload.get("hidden", payload.get("enabled", False)))
        now_ms = self._now_ms()

        with self.db.transaction() as conn:
            if want_hidden:
                slot_hash = self._validate_slot_hash(str(payload.get("hiddenSlotHash") or ""))
                can_hide, my_tier = self._can_hide_rating(conn, user_id)
                if not can_hide:
                    raise ClassRatingError(
                        "subscription_required",
                        "Скрытие себя в рейтинге доступно с тарифа Pro или с ключом разработчика.",
                        403,
                    )
                existing = conn.fetchone("SELECT user_id FROM class_rating_hidden_slots WHERE user_id = ?", (user_id,))
                if existing:
                    conn.execute(
                        "UPDATE class_rating_hidden_slots SET class_scope_hash = ?, hidden_slot_hash = ?, "
                        "enabled = 1, updated_at = ? WHERE user_id = ?",
                        (scope, slot_hash, now_ms, user_id),
                    )
                else:
                    conn.execute(
                        "INSERT INTO class_rating_hidden_slots(user_id, class_scope_hash, hidden_slot_hash, enabled, updated_at) "
                        "VALUES (?, ?, ?, 1, ?)",
                        (user_id, scope, slot_hash, now_ms),
                    )
                # Ensure a hidden user never leaks through Skull Flow opt-in entries.
                conn.execute("DELETE FROM class_rating_entries WHERE user_id = ?", (user_id,))
                conn.execute("DELETE FROM class_rating_opt_in WHERE user_id = ?", (user_id,))
            else:
                conn.execute("DELETE FROM class_rating_hidden_slots WHERE user_id = ?", (user_id,))

        return self.get_hidden_slots(user_id=user_id, class_scope_hash=scope)

    def get_rating(
        self,
        user_id: str,
        class_scope_hash: str,
        subject_key: str = "all",
        period_key: str = "year",
    ) -> dict[str, Any]:
        scope = self._validate_hash(class_scope_hash)
        subj = self._validate_subject_key(subject_key)
        period = self._validate_period_key(period_key)

        with self.db.transaction() as conn:
            mine = conn.fetchone(
                "SELECT class_scope_hash, enabled, display_name, avatar_url, updated_at "
                "FROM class_rating_opt_in WHERE user_id = ?",
                (user_id,),
            )
            is_opted_in = bool(mine and int(mine["enabled"] or 0) == 1 and mine["class_scope_hash"] == scope)
            opt_in_payload = {
                "enabled": is_opted_in,
                "displayName": str(mine["display_name"] or "") if is_opted_in else "",
                "avatarUrl": str(mine["avatar_url"] or "") if is_opted_in else "",
                "updatedAtMs": int(mine["updated_at"] or 0) if is_opted_in else 0,
            }
            if not is_opted_in:
                return {
                    "subjectKey": subj,
                    "periodKey": period,
                    "optIn": opt_in_payload,
                    "entries": [],
                }
            rows = conn.fetchall(
                """
                SELECT e.user_id, o.display_name, o.avatar_url,
                       e.rank_place, e.average_mark, e.rank_status, e.updated_at
                FROM class_rating_entries e
                JOIN class_rating_opt_in o ON o.user_id = e.user_id
                LEFT JOIN class_rating_hidden_slots h
                  ON h.user_id = e.user_id AND h.class_scope_hash = e.class_scope_hash AND h.enabled = 1
                WHERE e.class_scope_hash = ?
                  AND e.subject_key = ?
                  AND e.period_key = ?
                  AND o.enabled = 1
                  AND o.class_scope_hash = ?
                  AND (h.user_id IS NULL OR e.user_id = ?)
                """,
                (scope, subj, period, scope, user_id),
            )
            filtered_rows = list(rows)

        entries = [
            {
                "isCurrentUser": r["user_id"] == user_id,
                "displayName": str(r["display_name"] or ""),
                "avatarUrl": str(r["avatar_url"] or ""),
                "rankPlace": int(r["rank_place"] or 0),
                "averageMark": round(float(r["average_mark"] or 0.0), 4),
                "rankStatus": str(r["rank_status"] or "stable"),
                "updatedAtMs": int(r["updated_at"] or 0),
            }
            for r in filtered_rows
        ]
        entries.sort(
            key=lambda item: (
                item["rankPlace"] if item["rankPlace"] > 0 else 10**6,
                -item["averageMark"],
                item["displayName"].lower(),
            )
        )
        return {
            "subjectKey": subj,
            "periodKey": period,
            "optIn": opt_in_payload,
            "entries": entries,
        }

    def upsert_entry(self, user_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        scope = self._validate_hash(str(payload.get("classScopeHash") or ""))
        subj = self._validate_subject_key(str(payload.get("subjectKey") or "all"))
        period = self._validate_period_key(str(payload.get("periodKey") or "year"))
        display_name = str(payload.get("displayName") or "").strip()[:80]
        if not display_name:
            raise ClassRatingError("display_name_required", "Display name is required for opt-in rating.", 400)
        avatar_url = self._validate_avatar_url(str(payload.get("avatarUrl") or ""))

        try:
            avg_raw = float(payload.get("averageMark", 0.0))
        except (TypeError, ValueError):
            raise ClassRatingError("invalid_average_mark", "Invalid average mark.", 400)
        if not math.isfinite(avg_raw) or avg_raw < 0.0 or avg_raw > 5.0:
            raise ClassRatingError("invalid_average_mark", "Average mark must be within [0, 5].", 400)

        try:
            rank_place = int(payload.get("rankPlace", 0))
        except (TypeError, ValueError):
            raise ClassRatingError("invalid_rank_place", "Invalid rank place.", 400)
        if rank_place < 0 or rank_place > 200:
            raise ClassRatingError("invalid_rank_place", "Rank place must be within [0, 200].", 400)

        rank_status = str(payload.get("rankStatus") or "stable").strip().lower()
        if rank_status not in _ALLOWED_STATUSES:
            rank_status = "stable"

        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            # If user switches class scope, clear previous-scope entries so old data never lingers.
            conn.execute(
                "DELETE FROM class_rating_entries WHERE user_id = ? AND class_scope_hash != ?",
                (user_id, scope),
            )
            existing = conn.fetchone("SELECT user_id FROM class_rating_opt_in WHERE user_id = ?", (user_id,))
            if existing:
                conn.execute(
                    "UPDATE class_rating_opt_in SET class_scope_hash = ?, enabled = 1, "
                    "display_name = ?, avatar_url = ?, updated_at = ? WHERE user_id = ?",
                    (scope, display_name, avatar_url, now_ms, user_id),
                )
            else:
                conn.execute(
                    "INSERT INTO class_rating_opt_in (user_id, class_scope_hash, enabled, display_name, avatar_url, updated_at) "
                    "VALUES (?, ?, 1, ?, ?, ?)",
                    (user_id, scope, display_name, avatar_url, now_ms),
                )

            entry_exists = conn.fetchone(
                "SELECT user_id FROM class_rating_entries "
                "WHERE user_id = ? AND class_scope_hash = ? AND subject_key = ? AND period_key = ?",
                (user_id, scope, subj, period),
            )
            if entry_exists:
                conn.execute(
                    "UPDATE class_rating_entries SET rank_place = ?, average_mark = ?, rank_status = ?, updated_at = ? "
                    "WHERE user_id = ? AND class_scope_hash = ? AND subject_key = ? AND period_key = ?",
                    (rank_place, avg_raw, rank_status, now_ms, user_id, scope, subj, period),
                )
            else:
                conn.execute(
                    "INSERT INTO class_rating_entries "
                    "(user_id, class_scope_hash, subject_key, period_key, rank_place, average_mark, rank_status, updated_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    (user_id, scope, subj, period, rank_place, avg_raw, rank_status, now_ms),
                )

        return self.get_rating(user_id=user_id, class_scope_hash=scope, subject_key=subj, period_key=period)

    def withdraw(self, user_id: str) -> dict[str, Any]:
        with self.db.transaction() as conn:
            conn.execute("DELETE FROM class_rating_entries WHERE user_id = ?", (user_id,))
            conn.execute("DELETE FROM class_rating_opt_in WHERE user_id = ?", (user_id,))
        return {"ok": True, "optIn": {"enabled": False, "displayName": "", "avatarUrl": "", "updatedAtMs": 0}}
