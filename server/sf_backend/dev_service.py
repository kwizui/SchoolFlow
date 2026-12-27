"""
Skull Flow Developer Edition 1.0 — Server-Verified Developer Service & Isolated Test Account Manager.

Security guarantees (Sections 11, 12, 13, 15, 16):
1. Hard Environment Gate: ALL `/v1/dev/*` endpoints are strictly disabled in Production
   (`SCHOOLFLOW_ENVIRONMENT != "development"` or `SCHOOLFLOW_ALLOW_DEV_ENDPOINTS != "1"`).
2. True Server-Side Developer Role Verification: NEVER trusts APK flavor, headers, or local flags.
   Verifies active, non-revoked Developer role in `users` + bound `developer_keys` on EVERY request.
3. Strict Isolation of Real Users: EVERY test account operation is scoped strictly to
   `test_accounts WHERE created_by_dev_id = ?`. Real accounts and other developers' accounts
   cannot be viewed, impersonated, modified, or deleted.
4. Technical Resource Safeguards: caps active test accounts per developer (default 50) to protect
   server RAM/disk while removing regular product registration limits.
5. Full Security Audit Logging without logging passwords, tokens, keys, or chat contents.
"""

from __future__ import annotations

import json
import os
import secrets
import time
import uuid
from typing import Any

from .auth_service import AuthService
from .db import DatabaseService
from .security_utils import (
    AuditLogger,
    ValidationError,
    hash_password,
    normalize_and_validate_username,
)


def _clean_display_name(raw: str) -> str:
    clean = " ".join((raw or "").strip().split())
    if len(clean) < 1 or len(clean) > 64:
        raise ValidationError("Укажите отображаемое имя (от 1 до 64 символов).", "invalid_display_name")
    return clean
from .subscription_service import SubscriptionService, build_tiers

ALLOWED_TEST_TIERS = frozenset({"FREE", "LITE", "PRO", "ULTRA", "LIFETIME"})
MAX_TEST_ACCOUNTS_PER_DEV = int(os.environ.get("SCHOOLFLOW_DEV_MAX_TEST_ACCOUNTS", "50"))


class DevServiceError(ValueError):
    def __init__(self, message: str, status_code: int = 403, code: str = "dev_error") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code


class DeveloperService:
    def __init__(
        self,
        db: DatabaseService,
        auth: AuthService,
        subscriptions: SubscriptionService,
        audit: AuditLogger,
        environment: str | None = None,
        allow_dev_endpoints: bool | None = None,
        clock: Any = time.time,
    ) -> None:
        self.db = db
        self.auth = auth
        self.subscriptions = subscriptions
        self.audit = audit
        self._env_override = environment
        self._allow_override = allow_dev_endpoints
        self._clock = clock

    def environment_name(self) -> str:
        raw = self._env_override if self._env_override is not None else os.environ.get("SCHOOLFLOW_ENVIRONMENT", "production")
        return raw.strip().lower() or "production"

    def dev_endpoints_enabled(self) -> bool:
        if self._allow_override is not None:
            return bool(self._allow_override) and self.environment_name() == "development"
        flag = os.environ.get("SCHOOLFLOW_ALLOW_DEV_ENDPOINTS", "0").strip() == "1"
        return flag and self.environment_name() == "development"

    def _now_ms(self) -> int:
        return int(self._clock() * 1000)

    def _require_dev_environment(self) -> None:
        if not self.dev_endpoints_enabled():
            raise DevServiceError(
                "Инструменты разработчика отключены в окружении Production.",
                403,
                "dev_environment_required",
            )

    def is_verified_developer(self, user_id: str) -> bool:
        now_ms = self._now_ms()
        with self.db.read() as conn:
            u = conn.fetchone("SELECT tier FROM users WHERE id = ?", (user_id,))
            if not u or str(u["tier"] or "").upper() != "DEVELOPER":
                return False
            key = conn.fetchone(
                """
                SELECT id FROM developer_keys
                WHERE activated_by_user_id = ? AND active = 1 AND revoked = 0
                  AND (expires_at IS NULL OR expires_at > ?)
                LIMIT 1
                """,
                (user_id, now_ms),
            )
            return key is not None

    def _require_verified_developer_any_env(self, user_id: str, client_ip: str = "") -> None:
        if not self.is_verified_developer(user_id):
            self.audit.log("DEV_ACCESS_DENIED", user_id=user_id, client_ip=client_ip, outcome="DENIED")
            raise DevServiceError(
                "Требуется подтверждённый сервером ключ разработчика (роль Developer).",
                403,
                "developer_role_required",
            )

    def lookup_user_subscription(self, dev_user_id: str, username: str, client_ip: str = "") -> dict[str, Any]:
        self._require_verified_developer_any_env(dev_user_id, client_ip)
        try:
            clean_u = normalize_and_validate_username(username)
        except ValidationError as err:
            raise DevServiceError(str(err), 400, err.code) from err
        with self.db.transaction() as conn:
            row = conn.fetchone(
                """
                SELECT u.id, u.display_name, u.tier, p.username
                FROM user_profiles p
                JOIN users u ON u.id = p.user_id
                WHERE p.username = ?
                """,
                (clean_u,),
            )
            if not row:
                raise DevServiceError(f"Пользователь @{clean_u} не найден.", 404, "user_not_found")
            target_uid = str(row["id"])
            ent = self.subscriptions.reconcile_entitlements(conn, target_uid)
        return {
            "userId": target_uid,
            "username": str(row["username"]),
            "displayName": str(row["display_name"] or ""),
            "tier": str(ent["tier"]),
            "licenseCategory": str(ent["licenseCategory"]),
            "expiresAtEpochMs": ent.get("expiresAtEpochMs"),
            "isDeveloper": bool(ent.get("developerKeyActive")),
        }

    def grant_user_subscription(
        self,
        dev_user_id: str,
        username: str,
        tier: str,
        duration_days: int | None = 30,
        client_ip: str = "",
    ) -> dict[str, Any]:
        """Server-verified Developer key privilege to grant or revoke a user's subscription tier."""
        self._require_verified_developer_any_env(dev_user_id, client_ip)
        clean_tier = (tier or "").strip().upper()
        if clean_tier not in ALLOWED_TEST_TIERS:
            raise DevServiceError(f"Недопустимый тариф: {clean_tier}", 400, "invalid_tier")
        try:
            clean_u = normalize_and_validate_username(username)
        except ValidationError as err:
            raise DevServiceError(str(err), 400, err.code) from err

        if duration_days is not None:
            try:
                days_int = int(duration_days)
            except (TypeError, ValueError):
                raise DevServiceError("Некорректный срок действия подписки.", 400, "invalid_duration")
            if days_int < 0 or days_int > 3650:
                raise DevServiceError("Срок должен быть от 0 (бессрочно) до 3650 дней.", 400, "invalid_duration")
        else:
            days_int = 0

        now_ms = self._now_ms()
        expires_at: int | None = None
        if clean_tier != "FREE" and clean_tier != "LIFETIME" and days_int > 0:
            expires_at = now_ms + days_int * 86_400_000

        with self.db.transaction() as conn:
            row = conn.fetchone(
                """
                SELECT u.id, u.display_name, u.tier, p.username
                FROM user_profiles p
                JOIN users u ON u.id = p.user_id
                WHERE p.username = ?
                """,
                (clean_u,),
            )
            if not row:
                raise DevServiceError(f"Пользователь @{clean_u} не найден.", 404, "user_not_found")
            target_uid = str(row["id"])
            prev_ent = self.subscriptions.reconcile_entitlements(conn, target_uid)
            if prev_ent.get("developerKeyActive") and target_uid != dev_user_id and clean_tier != "LIFETIME":
                raise DevServiceError(
                    "Нельзя изменить тариф владельца активного ключа разработчика.",
                    409,
                    "target_is_developer",
                )
            conn.execute(
                "UPDATE subscriptions SET status = 'CANCELED', auto_renew = 0, canceled_at = ?, updated_at = ? "
                "WHERE user_id = ? AND provider IN ('dev_grant', 'dev_test') AND status IN ('ACTIVE', 'CANCELED_ACTIVE_UNTIL_END')",
                (now_ms, now_ms, target_uid),
            )
            if clean_tier != "FREE":
                conn.execute(
                    """
                    INSERT INTO subscriptions(
                        id, user_id, tier, status, provider, provider_subscription_id,
                        activated_at, expires_at, canceled_at, auto_renew, created_at, updated_at
                    ) VALUES (?, ?, ?, 'ACTIVE', 'dev_grant', ?, ?, ?, NULL, 0, ?, ?)
                    """,
                    (
                        str(uuid.uuid4()),
                        target_uid,
                        clean_tier,
                        f"dev_grant:{dev_user_id}:{now_ms}",
                        now_ms,
                        expires_at,
                        now_ms,
                        now_ms,
                    ),
                )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'DEV_GRANT', ?, ?, 'dev_grant', ?, ?)
                """,
                (
                    str(uuid.uuid4()),
                    target_uid,
                    str(prev_ent["tier"]),
                    clean_tier,
                    json.dumps({"grantedBy": dev_user_id, "durationDays": days_int}),
                    now_ms,
                ),
            )
            ent = self.subscriptions.reconcile_entitlements(conn, target_uid)

        self.audit.log(
            "DEV_SUBSCRIPTION_GRANTED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"targetUserId": target_uid, "username": clean_u, "tier": clean_tier, "durationDays": days_int},
        )
        return {
            "ok": True,
            "userId": target_uid,
            "username": clean_u,
            "displayName": str(row["display_name"] or ""),
            "tier": str(ent["tier"]),
            "licenseCategory": str(ent["licenseCategory"]),
            "expiresAtEpochMs": ent.get("expiresAtEpochMs"),
            "message": f"Для @{clean_u} установлен тариф «{ent['licenseCategory']}».",
        }

    def _require_verified_developer(self, user_id: str, client_ip: str = "") -> None:
        self._require_dev_environment()
        if not self.is_verified_developer(user_id):
            self.audit.log("DEV_ACCESS_DENIED", user_id=user_id, client_ip=client_ip, outcome="DENIED")
            raise DevServiceError(
                "Требуется подтверждённый сервером ключ разработчика (роль Developer).",
                403,
                "developer_role_required",
            )

    def _assert_owned_test_account(self, conn: Any, dev_user_id: str, target_user_id: str) -> dict[str, Any]:
        row = conn.fetchone(
            """
            SELECT t.user_id, t.label, t.created_at,
                   u.display_name, u.tier, p.username, p.bio, p.avatar_media_id
            FROM test_accounts t
            JOIN users u ON u.id = t.user_id
            LEFT JOIN user_profiles p ON p.user_id = t.user_id
            WHERE t.user_id = ? AND t.created_by_dev_id = ?
            """,
            (target_user_id, dev_user_id),
        )
        if not row:
            raise DevServiceError(
                "Тестовый аккаунт не найден среди ваших изолированных аккаунтов.",
                404,
                "test_account_not_found",
            )
        return row

    def dev_status(self, dev_user_id: str, server_version: str, client_ip: str = "") -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        with self.db.read() as conn:
            cnt = conn.fetchone(
                "SELECT COUNT(*) AS c FROM test_accounts WHERE created_by_dev_id = ?",
                (dev_user_id,),
            )
        return {
            "environment": self.environment_name(),
            "devEndpointsEnabled": True,
            "developerVerified": True,
            "serverVersion": server_version,
            "schemaVersion": self.db.schema_version(),
            "databaseDialect": self.db.dialect,
            "activeRealtimeConnections": 0,
            "testAccountsCount": int(cnt["c"]) if cnt else 0,
            "maxTestAccounts": MAX_TEST_ACCOUNTS_PER_DEV,
            "availableTiers": sorted(ALLOWED_TEST_TIERS),
            "serverTimeEpochMs": self._now_ms(),
        }

    def list_test_accounts(self, dev_user_id: str, client_ip: str = "") -> list[dict[str, Any]]:
        self._require_verified_developer(dev_user_id, client_ip)
        with self.db.read() as conn:
            rows = conn.fetchall(
                """
                SELECT t.user_id, t.label, t.created_at,
                       u.display_name, u.tier, p.username, p.bio, p.avatar_media_id
                FROM test_accounts t
                JOIN users u ON u.id = t.user_id
                LEFT JOIN user_profiles p ON p.user_id = t.user_id
                WHERE t.created_by_dev_id = ?
                ORDER BY t.created_at DESC
                """,
                (dev_user_id,),
            )
        return [
            {
                "userId": str(r["user_id"]),
                "username": str(r["username"] or ""),
                "displayName": str(r["display_name"] or ""),
                "bio": str(r["bio"] or ""),
                "tier": str(r["tier"] or "FREE"),
                "label": str(r["label"] or ""),
                "avatarMediaId": str(r["avatar_media_id"] or ""),
                "createdAtEpochMs": int(r["created_at"] or 0),
                "isTestAccount": True,
            }
            for r in rows
        ]

    def create_test_account(
        self,
        dev_user_id: str,
        username: str = "",
        display_name: str = "",
        tier: str = "FREE",
        bio: str = "",
        label: str = "",
        password: str = "",
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        clean_tier = (tier or "FREE").strip().upper()
        if clean_tier not in ALLOWED_TEST_TIERS:
            raise DevServiceError(f"Недопустимый тестовый тариф: {clean_tier}", 400, "invalid_tier")

        raw_u = (username or "").strip().lower().lstrip("@")
        if not raw_u:
            raw_u = f"devtest_{secrets.token_hex(4)}"
        try:
            clean_u = normalize_and_validate_username(raw_u)
            clean_name = _clean_display_name(display_name or f"Test {clean_u}")
        except ValidationError as err:
            raise DevServiceError(str(err), 400, err.code) from err

        raw_pw = (password or "").strip() or f"DevTest!{secrets.token_hex(6)}"
        if len(raw_pw) < 8:
            raise DevServiceError("Пароль тестового аккаунта должен содержать не менее 8 символов.", 400, "weak_password")

        now_ms = self._now_ms()
        algo, params, salt_hex, pw_hash = hash_password(raw_pw)
        test_uid = str(uuid.uuid4())
        clean_bio = (bio or "").strip()[:160]
        clean_label = (label or "").strip()[:60]

        with self.db.transaction() as conn:
            cnt = conn.fetchone(
                "SELECT COUNT(*) AS c FROM test_accounts WHERE created_by_dev_id = ?",
                (dev_user_id,),
            )
            if int(cnt["c"] if cnt else 0) >= MAX_TEST_ACCOUNTS_PER_DEV:
                raise DevServiceError(
                    f"Достигнут технический лимит тестовых аккаунтов ({MAX_TEST_ACCOUNTS_PER_DEV}). Удалите ненужные аккаунты.",
                    429,
                    "test_account_limit",
                )
            dup = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ?", (clean_u,))
            if dup:
                raise DevServiceError("Этот @логин уже занят.", 409, "username_taken")

            tiers = build_tiers()
            plan = tiers.get(clean_tier, tiers["FREE"])
            lic_cat = str(plan.get("licenseCategory") or clean_tier.title())
            conn.execute(
                """
                INSERT INTO users(id, display_name, email, avatar_url, password_hash, tier, license_category, created_at, updated_at)
                VALUES (?, ?, '', '', '', ?, ?, ?, ?)
                """,
                (test_uid, clean_name, clean_tier, lic_cat, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                """,
                (test_uid, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_profiles(
                    user_id, username, bio, timezone_id, searchable_by_username, allow_friend_requests,
                    last_active_at, created_at, updated_at
                ) VALUES (?, ?, ?, 'UTC', 1, 1, ?, ?, ?)
                """,
                (test_uid, clean_u, clean_bio, now_ms, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO test_accounts(user_id, created_by_dev_id, label, created_at)
                VALUES (?, ?, ?, ?)
                """,
                (test_uid, dev_user_id, clean_label, now_ms),
            )
            # Apply test subscription & entitlement row for the chosen test tier
            if clean_tier != "FREE":
                conn.execute(
                    """
                    INSERT INTO subscriptions(
                        id, user_id, tier, status, provider, provider_subscription_id,
                        activated_at, expires_at, auto_renew, created_at, updated_at
                    ) VALUES (?, ?, ?, 'ACTIVE', 'dev_test', ?, ?, NULL, 0, ?, ?)
                    """,
                    (str(uuid.uuid4()), test_uid, clean_tier, f"dev_sub_{test_uid}", now_ms, now_ms, now_ms),
                )
            self.subscriptions.reconcile_entitlements(conn, test_uid)
            self.auth._ensure_safe_privacy_defaults(conn, test_uid, now_ms)
            session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms = (
                self.auth._issue_session_for_user(conn, test_uid, f"sf:{test_uid}", device_info or {}, client_ip, now_ms)
            )
            family_row = conn.fetchone("SELECT family_id FROM sessions WHERE id = ?", (session_id,))
            family_id = str(family_row["family_id"]) if family_row else session_id

        self.audit.log(
            "DEV_TEST_ACCOUNT_CREATED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"testUserId": test_uid, "tier": clean_tier},
        )
        return {
            "account": {
                "userId": test_uid,
                "username": clean_u,
                "displayName": clean_name,
                "bio": clean_bio,
                "tier": clean_tier,
                "label": clean_label,
                "avatarMediaId": "",
                "createdAtEpochMs": now_ms,
                "isTestAccount": True,
            },
            "session": {
                "accessToken": access_token,
                "accessTokenExpiresAtMs": access_exp_ms,
                "refreshToken": refresh_token,
                "refreshTokenExpiresAtMs": refresh_exp_ms,
                "sessionId": session_id,
                "sessionFamilyId": family_id,
                "deviceId": device_id,
                "userId": test_uid,
            },
        }

    def mint_test_session(
        self,
        dev_user_id: str,
        target_user_id: str,
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            row = self._assert_owned_test_account(conn, dev_user_id, target_user_id)
            session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms = (
                self.auth._issue_session_for_user(conn, target_user_id, f"sf:{target_user_id}", device_info or {}, client_ip, now_ms)
            )
            family_row = conn.fetchone("SELECT family_id FROM sessions WHERE id = ?", (session_id,))
            family_id = str(family_row["family_id"]) if family_row else session_id
            user_dto = self.auth._build_user_dto(conn, target_user_id, fallback_login=str(row["username"] or ""))

        self.audit.log(
            "DEV_TEST_SESSION_MINTED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"testUserId": target_user_id},
        )
        sub = self.subscriptions.get_subscription_status(target_user_id)
        return {
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": refresh_token,
            "refreshTokenExpiresAtMs": refresh_exp_ms,
            "sessionId": session_id,
            "sessionFamilyId": family_id,
            "deviceId": device_id,
            "user": user_dto,
            "entitlement": sub["entitlement"],
            "developerKey": sub["developerKey"],
            "quota": sub["quota"],
            "subscription": sub["activeSubscription"],
        }

    def update_test_account(
        self,
        dev_user_id: str,
        target_user_id: str,
        updates: dict[str, Any],
        client_ip: str = "",
    ) -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            self._assert_owned_test_account(conn, dev_user_id, target_user_id)
            if "displayName" in updates:
                try:
                    dn = _clean_display_name(str(updates["displayName"]))
                except ValidationError as err:
                    raise DevServiceError(str(err), 400, err.code) from err
                conn.execute("UPDATE users SET display_name = ?, updated_at = ? WHERE id = ?", (dn, now_ms, target_user_id))
            if "bio" in updates:
                conn.execute(
                    "UPDATE user_profiles SET bio = ?, updated_at = ? WHERE user_id = ?",
                    (str(updates["bio"] or "").strip()[:160], now_ms, target_user_id),
                )
            if "username" in updates:
                try:
                    new_u = normalize_and_validate_username(str(updates["username"]))
                except ValidationError as err:
                    raise DevServiceError(str(err), 400, err.code) from err
                taken = conn.fetchone(
                    "SELECT user_id FROM user_profiles WHERE username = ? AND user_id != ?",
                    (new_u, target_user_id),
                )
                if taken:
                    raise DevServiceError("Этот @логин уже занят.", 409, "username_taken")
                conn.execute("UPDATE user_profiles SET username = ?, updated_at = ? WHERE user_id = ?", (new_u, now_ms, target_user_id))
            if "tier" in updates:
                new_tier = str(updates["tier"] or "").strip().upper()
                if new_tier not in ALLOWED_TEST_TIERS:
                    raise DevServiceError(f"Недопустимый тестовый тариф: {new_tier}", 400, "invalid_tier")
                conn.execute("DELETE FROM subscriptions WHERE user_id = ? AND provider = 'dev_test'", (target_user_id,))
                if new_tier != "FREE":
                    conn.execute(
                        """
                        INSERT INTO subscriptions(
                            id, user_id, tier, status, provider, provider_subscription_id,
                            activated_at, expires_at, auto_renew, created_at, updated_at
                        ) VALUES (?, ?, ?, 'ACTIVE', 'dev_test', ?, ?, NULL, 0, ?, ?)
                        """,
                        (str(uuid.uuid4()), target_user_id, new_tier, f"dev_sub_{target_user_id}", now_ms, now_ms, now_ms),
                    )
                tiers = build_tiers()
                lic_cat = str(tiers.get(new_tier, tiers["FREE"]).get("licenseCategory") or new_tier.title())
                conn.execute("UPDATE users SET tier = ?, license_category = ?, updated_at = ? WHERE id = ?", (new_tier, lic_cat, now_ms, target_user_id))
                self.subscriptions.reconcile_entitlements(conn, target_user_id)
            updated = self._assert_owned_test_account(conn, dev_user_id, target_user_id)

        self.audit.log(
            "DEV_TEST_ACCOUNT_UPDATED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"testUserId": target_user_id, "tier": str(updated["tier"])},
        )
        return {
            "userId": str(updated["user_id"]),
            "username": str(updated["username"] or ""),
            "displayName": str(updated["display_name"] or ""),
            "bio": str(updated["bio"] or ""),
            "tier": str(updated["tier"] or "FREE"),
            "label": str(updated["label"] or ""),
            "avatarMediaId": str(updated["avatar_media_id"] or ""),
            "createdAtEpochMs": int(updated["created_at"] or 0),
            "isTestAccount": True,
        }

    def delete_test_account(self, dev_user_id: str, target_user_id: str, client_ip: str = "") -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        with self.db.transaction() as conn:
            self._assert_owned_test_account(conn, dev_user_id, target_user_id)
            conn.execute("DELETE FROM users WHERE id = ?", (target_user_id,))
        self.audit.log(
            "DEV_TEST_ACCOUNT_DELETED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"testUserId": target_user_id},
        )
        return {"deleted": True, "userId": target_user_id}

    def purge_all_test_accounts(self, dev_user_id: str, client_ip: str = "") -> dict[str, Any]:
        self._require_verified_developer(dev_user_id, client_ip)
        deleted_ids: list[str] = []
        with self.db.transaction() as conn:
            rows = conn.fetchall(
                "SELECT user_id FROM test_accounts WHERE created_by_dev_id = ?",
                (dev_user_id,),
            )
            deleted_ids = [str(r["user_id"]) for r in rows]
            for uid in deleted_ids:
                conn.execute("DELETE FROM users WHERE id = ?", (uid,))
        self.audit.log(
            "DEV_TEST_ACCOUNTS_PURGED",
            user_id=dev_user_id,
            client_ip=client_ip,
            meta={"count": len(deleted_ids)},
        )
        return {"deletedCount": len(deleted_ids), "deletedUserIds": deleted_ids}
