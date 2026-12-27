"""
Account Service for School Flow 1.8.

- Profile retrieval (avatar, name, email, Google sub, devices, subscription & sync state)
- Registered device listing & revocation
- Full GDPR-compliant JSON export of strictly user-owned data
- Full permanent cascading account deletion (`DELETE /v1/account`)
"""

from __future__ import annotations

import time
from typing import Any

from .db import DatabaseService
from .subscription_service import SubscriptionService


class AccountService:
    def __init__(self, db: DatabaseService, subscriptions: SubscriptionService) -> None:
        self.db = db
        self.subscriptions = subscriptions

    def get_account_profile(self, user_id: str) -> dict[str, Any]:
        sub_status = self.subscriptions.get_subscription_status(user_id)
        with self.db.read() as conn:
            user = conn.fetchone(
                """
                SELECT u.id, u.display_name, u.email, u.avatar_url, u.tier, u.license_category, u.created_at,
                       ai.provider_sub AS google_sub,
                       p.username, p.bio, p.avatar_media_id, p.recovery_email, p.recovery_email_verified,
                       p.timezone_id, p.searchable_by_username, p.allow_friend_requests
                FROM users u
                LEFT JOIN auth_identities ai ON ai.user_id = u.id AND ai.provider = 'google'
                LEFT JOIN user_profiles p ON p.user_id = u.id
                WHERE u.id = ?
                """,
                (user_id,),
            )
            if not user:
                raise ValueError("Аккаунт не найден.")
            has_pw = (
                conn.fetchone("SELECT 1 AS ok FROM user_credentials WHERE user_id = ?", (user_id,)) is not None
                or conn.fetchone("SELECT 1 AS ok FROM password_credentials WHERE user_id = ?", (user_id,)) is not None
            )
            linked_providers = []
            if has_pw:
                linked_providers.append("skullflow_password")
            if user["google_sub"]:
                linked_providers.append("google")
            devices = conn.fetchall(
                """
                SELECT id, device_name, platform, os_version, app_version, last_seen_at, created_at
                FROM devices
                WHERE user_id = ?
                ORDER BY last_seen_at DESC
                """,
                (user_id,),
            )
            seq_row = conn.fetchone(
                "SELECT MAX(seq) AS max_seq, MAX(created_at) AS last_at FROM sync_changes WHERE user_id = ?",
                (user_id,),
            )
            counts: dict[str, int] = {}
            for table, key in (
                ("subjects", "subjects"),
                ("lessons", "lessons"),
                ("grades", "grades"),
                ("homework", "homework"),
                ("widget_configs", "widgets"),
                ("chats", "chats"),
            ):
                r = conn.fetchone(
                    f"SELECT COUNT(*) AS cnt FROM {table} WHERE user_id = ? AND deleted_at IS NULL",
                    (user_id,),
                )
                counts[key] = int(r["cnt"]) if r else 0

        dev_info = sub_status.get("developerKey") or {}
        return {
            "user": {
                "id": user["id"],
                "username": user["username"] or "",
                "googleSub": user["google_sub"] or "",
                "displayName": user["display_name"],
                "bio": user["bio"] or "",
                "email": user["email"],
                "recoveryEmail": user["recovery_email"] or "",
                "recoveryEmailVerified": bool(user["recovery_email_verified"]) if user["recovery_email_verified"] is not None else False,
                "avatarUrl": user["avatar_url"],
                "avatarMediaId": user["avatar_media_id"] or "",
                "timezoneId": user["timezone_id"] or "UTC",
                "searchableByUsername": bool(user["searchable_by_username"]) if user["searchable_by_username"] is not None else True,
                "allowFriendRequests": bool(user["allow_friend_requests"]) if user["allow_friend_requests"] is not None else True,
                "linkedProviders": linked_providers,
                "tier": sub_status["entitlement"]["tier"],
                "licenseCategory": sub_status["entitlement"]["licenseCategory"],
                "isDeveloper": bool(dev_info.get("active", False)) or sub_status["entitlement"]["tier"] == "DEVELOPER",
                "isAdmin": False,
                "developerKeyPrefix": dev_info.get("keyPrefix", ""),
                "developerActivatedAt": int(dev_info.get("activatedAtEpochMs") or 0),
                "createdAtEpochMs": user["created_at"],
            },
            "developerKey": dev_info,
            "subscription": sub_status["activeSubscription"],
            "entitlement": sub_status["entitlement"],
            "quota": sub_status["quota"],
            "sync": {
                "latestSeq": int(seq_row["max_seq"]) if seq_row and seq_row["max_seq"] is not None else 0,
                "lastChangeAtEpochMs": int(seq_row["last_at"]) if seq_row and seq_row["last_at"] is not None else 0,
                "counts": counts,
                "hasCloudData": any(v > 0 for v in counts.values()),
            },
            "devices": [
                {
                    "id": d["id"],
                    "deviceName": d["device_name"],
                    "platform": d["platform"],
                    "osVersion": d["os_version"],
                    "appVersion": d["app_version"],
                    "lastSeenAtEpochMs": d["last_seen_at"],
                    "createdAtEpochMs": d["created_at"],
                }
                for d in devices
            ],
        }

    def export_user_data(self, user_id: str) -> dict[str, Any]:
        """Exports strictly the authenticated user's own data across all relational tables."""
        with self.db.read() as conn:
            user = conn.fetchone(
                "SELECT id, display_name, email, avatar_url, tier, license_category, created_at FROM users WHERE id = ?",
                (user_id,),
            )
            if not user:
                raise ValueError("Аккаунт не найден.")
            settings = conn.fetchone("SELECT * FROM user_settings WHERE user_id = ?", (user_id,))
            export: dict[str, Any] = {
                "exportedAtEpochMs": int(time.time() * 1000),
                "schemaVersion": self.db.schema_version(),
                "user": user,
                "settings": settings,
            }
            for table in (
                "subjects",
                "schedules",
                "lessons",
                "breaks",
                "grades",
                "homework",
                "widget_configs",
                "chats",
                "messages",
                "subscriptions",
                "payments",
                "devices",
            ):
                export[table] = conn.fetchall(f"SELECT * FROM {table} WHERE user_id = ?", (user_id,))
        return export

    def delete_account(self, user_id: str) -> dict[str, Any]:
        """
        Permanently deletes user account and all linked rows via ON DELETE CASCADE
        in one atomic SQL transaction.
        """
        with self.db.transaction() as conn:
            exists = conn.fetchone("SELECT id FROM users WHERE id = ?", (user_id,))
            if not exists:
                raise ValueError("Аккаунт не найден.")
            # Detach developer keys (if any) without leaving dangling references
            conn.execute(
                "UPDATE developer_keys SET activated_by_user_id = NULL WHERE activated_by_user_id = ?",
                (user_id,),
            )
            conn.execute("DELETE FROM legacy_idempotency_keys WHERE user_id = ?", (user_id,))
            conn.execute("DELETE FROM dev_key_idempotency WHERE user_id = ?", (user_id,))
            # Cascading delete removes auth_identities, sessions, devices, user_settings,
            # subjects, schedules, lessons, breaks, grades, homework, widget_configs,
            # chats, messages, subscriptions, payments, entitlements, subscription_events,
            # ai_usage, sync_changes!
            conn.execute("DELETE FROM users WHERE id = ?", (user_id,))
        return {"deleted": True, "userId": user_id}
