"""
Subscription & Entitlement Service for School Flow 1.8.

- Server-authoritative tiers: FREE, LITE, PRO, ULTRA, LIFETIME, DEVELOPER.
- Preserves existing pricing, quotas, and model availability without altering prices.
- Handles expiration, cancellation, refund, restoration, and server-side AI quota checks.
- Provides a clean PaymentProviderAdapter interface (Google Play Billing / YooKassa)
  and NEVER fabricates fake successful payments when no real payment provider is configured.
"""

from __future__ import annotations

import datetime
import hashlib
import hmac
import json
import os
import secrets
import time
import uuid
from dataclasses import dataclass
from typing import Any, Callable

from .db import DatabaseService, DbConnection

DEV_KEY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
DEV_KEY_RATE_WINDOW_MS = 15 * 60 * 1000
DEV_KEY_MAX_FAILS_PER_WINDOW = 5


def normalize_access_code(raw: str) -> str:
    return "".join(ch for ch in (raw or "").strip().upper() if ch.isalnum() or ch == "-")


def hash_salted_code(code: str, salt: str) -> str:
    return hashlib.sha256(f"{salt}:{normalize_access_code(code)}".encode("utf-8")).hexdigest()


def generate_developer_key_code() -> str:
    parts = ["".join(secrets.choice(DEV_KEY_ALPHABET) for _ in range(6)) for _ in range(3)]
    return f"SF-DEV-{parts[0]}-{parts[1]}-{parts[2]}"


def mask_developer_key(code: str) -> str:
    norm = normalize_access_code(code)
    return f"SF-DEV-****-{norm[-4:]}" if len(norm) >= 10 else "SF-DEV-****"


def build_tiers() -> dict[str, dict[str, Any]]:
    return {
        "FREE": {
            "id": "FREE",
            "name": "Free",
            "licenseCategory": "Free",
            "priceRub": int(os.environ.get("PRICE_FREE_RUB", "0")),
            "dailyLimit": 25,
            "unlimitedDailyRequests": False,
            "maxImages": 2,
            "maxContextTokens": 24000,
            "maxOutputTokens": 2048,
            "chatHistory": False,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": False,
            "advancedWidgetCustomization": True,
            "expertProfiles": False,
            "experimentalProfiles": False,
            "allReasoningLevels": False,
        },
        "LITE": {
            "id": "LITE",
            "name": "Lite",
            "licenseCategory": "Lite",
            "priceRub": int(os.environ.get("PRICE_LITE_RUB", "199")),
            "dailyLimit": int(os.environ.get("QUOTA_LITE", "80")),
            "unlimitedDailyRequests": False,
            "maxImages": 4,
            "maxContextTokens": 64000,
            "maxOutputTokens": 4096,
            "chatHistory": True,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": True,
            "advancedWidgetCustomization": True,
            "expertProfiles": False,
            "experimentalProfiles": False,
            "allReasoningLevels": False,
        },
        "PRO": {
            "id": "PRO",
            "name": "Pro",
            "licenseCategory": "Pro",
            "priceRub": int(os.environ.get("PRICE_PRO_RUB", "499")),
            "dailyLimit": int(os.environ.get("QUOTA_PRO", "250")),
            "unlimitedDailyRequests": False,
            "maxImages": 6,
            "maxContextTokens": 128000,
            "maxOutputTokens": 4096,
            "chatHistory": True,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": True,
            "advancedWidgetCustomization": True,
            "expertProfiles": True,
            "experimentalProfiles": True,
            "allReasoningLevels": True,
        },
        "ULTRA": {
            "id": "ULTRA",
            "name": "Ultra",
            "licenseCategory": "Ultra",
            "priceRub": int(os.environ.get("PRICE_ULTRA_RUB", "999")),
            "dailyLimit": int(os.environ.get("QUOTA_ULTRA", "600")),
            "unlimitedDailyRequests": False,
            "maxImages": 8,
            "maxContextTokens": 256000,
            "maxOutputTokens": 8192,
            "chatHistory": True,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": True,
            "advancedWidgetCustomization": True,
            "expertProfiles": True,
            "experimentalProfiles": True,
            "allReasoningLevels": True,
        },
        "LIFETIME": {
            "id": "LIFETIME",
            "name": "Lifetime Tester Unlimited",
            "licenseCategory": "Lifetime Tester Unlimited",
            "priceRub": 0,
            "dailyLimit": -1,
            "unlimitedDailyRequests": True,
            "maxImages": 8,
            "maxContextTokens": 256000,
            "maxOutputTokens": 8192,
            "chatHistory": True,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": True,
            "advancedWidgetCustomization": True,
            "expertProfiles": True,
            "experimentalProfiles": True,
            "allReasoningLevels": True,
        },
        "DEVELOPER": {
            "id": "DEVELOPER",
            "name": "Developer",
            "licenseCategory": "Developer",
            "priceRub": 0,
            "dailyLimit": -1,
            "unlimitedDailyRequests": True,
            "maxImages": 8,
            "maxContextTokens": 1000000,
            "maxOutputTokens": 8192,
            "chatHistory": True,
            "aiWidgetCustomizer": True,
            "cloudScheduleImport": True,
            "cloudHomeworkImport": True,
            "cloudGradeImport": True,
            "premiumWidgets": True,
            "advancedWidgetCustomization": True,
            "expertProfiles": True,
            "experimentalProfiles": True,
            "allReasoningLevels": True,
        },
    }


TIER_RANK = {"FREE": 0, "LITE": 1, "PRO": 2, "ULTRA": 3, "LIFETIME": 4, "DEVELOPER": 5}
PAID_TIERS = {"LITE", "PRO", "ULTRA"}


@dataclass(frozen=True)
class VerifiedPurchase:
    provider: str
    external_payment_id: str
    provider_subscription_id: str
    tier: str
    amount_minor: int
    currency: str
    expires_at_ms: int
    auto_renew: bool
    raw: dict[str, Any]


class PaymentProviderError(ValueError):
    def __init__(self, message: str, status_code: int = 400, code: str = "payment_error") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code


class PaymentProviderAdapter:
    """
    Contract for real payment provider verification (Google Play Developer API / YooKassa).
    NEVER fakes successful billing when unconfigured.
    """

    def is_configured(self) -> bool:
        return False

    def provider_name(self) -> str:
        return "unconfigured"

    def verify_purchase(self, provider: str, purchase_token: str, product_id: str) -> VerifiedPurchase:
        raise PaymentProviderError(
            "Оплата подписок пока временно недоступна. Попробуйте позже.",
            status_code=501,
            code="payment_provider_not_configured",
        )


def utc_day_key(now_sec: float | None = None) -> str:
    dt = datetime.datetime.fromtimestamp(now_sec if now_sec is not None else time.time(), tz=datetime.timezone.utc)
    return dt.strftime("%Y-%m-%d")


def next_utc_midnight_ms(now_sec: float | None = None) -> int:
    dt = datetime.datetime.fromtimestamp(now_sec if now_sec is not None else time.time(), tz=datetime.timezone.utc)
    tomorrow = (dt + datetime.timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
    return int(tomorrow.timestamp() * 1000)


class SubscriptionService:
    def __init__(
        self,
        db: DatabaseService,
        payment_adapter: PaymentProviderAdapter | None = None,
        clock: Any = time.time,
        legacy_dev_key_bridge: Callable[[str, str], dict[str, Any] | None] | None = None,
        legacy_promo_bridge: Callable[[str, str], dict[str, Any] | None] | None = None,
    ) -> None:
        self.db = db
        self.tiers = build_tiers()
        self.payment_adapter = payment_adapter or PaymentProviderAdapter()
        self._clock = clock
        self.legacy_dev_key_bridge = legacy_dev_key_bridge
        self.legacy_promo_bridge = legacy_promo_bridge

    def _now_ms(self) -> int:
        return int(self._clock() * 1000)

    def plans_catalog(self) -> list[dict[str, Any]]:
        return [
            {
                "tier": k,
                "name": self.tiers[k]["name"],
                "priceRub": self.tiers[k]["priceRub"],
                "dailyLimit": self.tiers[k]["dailyLimit"],
                "maxContextTokens": self.tiers[k]["maxContextTokens"],
                "maxImages": self.tiers[k]["maxImages"],
                "chatHistory": self.tiers[k]["chatHistory"],
                "experimentalProfiles": self.tiers[k]["experimentalProfiles"],
                "allReasoningLevels": self.tiers[k]["allReasoningLevels"],
                "cloudScheduleImport": self.tiers[k]["cloudScheduleImport"],
            }
            for k in ("FREE", "LITE", "PRO", "ULTRA")
        ]

    def reconcile_entitlements(self, conn: DbConnection, user_id: str) -> dict[str, Any]:
        """
        Reconciles active developer keys, subscriptions (expiring elapsed ones automatically),
        and updates `entitlements` + `users.tier` atomically.
        """
        now_ms = self._now_ms()
        user = conn.fetchone("SELECT id, tier, license_category FROM users WHERE id = ?", (user_id,))
        if not user:
            raise PaymentProviderError("Пользователь не найден.", 404, "user_not_found")

        # 1. Auto-expire elapsed active subscriptions
        expired_rows = conn.fetchall(
            """
            SELECT id, tier FROM subscriptions
            WHERE user_id = ? AND status IN ('ACTIVE', 'CANCELED_ACTIVE_UNTIL_END')
              AND expires_at IS NOT NULL AND expires_at <= ?
            """,
            (user_id, now_ms),
        )
        for row in expired_rows:
            conn.execute(
                "UPDATE subscriptions SET status = 'EXPIRED', updated_at = ? WHERE id = ?",
                (now_ms, row["id"]),
            )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'EXPIRED', ?, 'FREE', 'system', ?, ?)
                """,
                (str(uuid.uuid4()), user_id, row["tier"], json.dumps({"subscriptionId": row["id"]}), now_ms),
            )

        # 2. Evaluate highest active entitlement
        best_tier = "FREE"
        best_source = "free"
        best_expires: int | None = None

        # Check server-verified active developer key (highest priority across all tiers)
        dev_key = conn.fetchone(
            """
            SELECT id, key_prefix, activated_at, expires_at FROM developer_keys
            WHERE activated_by_user_id = ? AND active = 1 AND revoked = 0
              AND (expires_at IS NULL OR expires_at > ?)
            ORDER BY activated_at DESC
            LIMIT 1
            """,
            (user_id, now_ms),
        )
        dev_key_active = dev_key is not None
        dev_key_prefix = str(dev_key["key_prefix"]) if dev_key else ""
        dev_activated_at = int(dev_key["activated_at"] or 0) if dev_key else 0
        if dev_key:
            best_tier = "DEVELOPER"
            best_source = "developer_key"
            best_expires = int(dev_key["expires_at"]) if dev_key["expires_at"] is not None else None

        # Check active subscriptions (including promo/lifetime & paid tiers)
        active_subs = conn.fetchall(
            """
            SELECT id, tier, status, provider, expires_at
            FROM subscriptions
            WHERE user_id = ? AND status IN ('ACTIVE', 'CANCELED_ACTIVE_UNTIL_END')
              AND (expires_at IS NULL OR expires_at > ?)
            ORDER BY updated_at DESC
            """,
            (user_id, now_ms),
        )
        for sub in active_subs:
            t = str(sub["tier"]).upper()
            if t in self.tiers and TIER_RANK.get(t, 0) > TIER_RANK.get(best_tier, 0):
                best_tier = t
                best_source = f"subscription:{sub['provider']}"
                best_expires = int(sub["expires_at"]) if sub["expires_at"] is not None else None

        spec = self.tiers[best_tier]
        conn.execute(
            "UPDATE users SET tier = ?, license_category = ?, updated_at = ? WHERE id = ?",
            (best_tier, spec["licenseCategory"], now_ms, user_id),
        )

        existing_ent = conn.fetchone("SELECT user_id FROM entitlements WHERE user_id = ?", (user_id,))
        ent_params = (
            best_tier,
            spec["licenseCategory"],
            int(spec["dailyLimit"]),
            1 if spec["unlimitedDailyRequests"] else 0,
            int(spec["maxContextTokens"]),
            int(spec["maxImages"]),
            1 if spec["chatHistory"] else 0,
            1 if spec["experimentalProfiles"] else 0,
            1 if spec["allReasoningLevels"] else 0,
            1 if spec["cloudScheduleImport"] else 0,
            best_source,
            best_expires,
            now_ms,
        )
        if existing_ent:
            conn.execute(
                """
                UPDATE entitlements
                SET tier = ?, license_category = ?, daily_limit = ?, unlimited_daily = ?,
                    max_context_tokens = ?, max_images = ?, chat_history = ?,
                    experimental_profiles = ?, all_reasoning_levels = ?, cloud_import = ?,
                    source = ?, expires_at = ?, updated_at = ?
                WHERE user_id = ?
                """,
                ent_params + (user_id,),
            )
        else:
            conn.execute(
                """
                INSERT INTO entitlements(
                    tier, license_category, daily_limit, unlimited_daily,
                    max_context_tokens, max_images, chat_history, experimental_profiles,
                    all_reasoning_levels, cloud_import, source, expires_at, updated_at, user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ent_params + (user_id,),
            )

        return {
            "tier": best_tier,
            "licenseCategory": spec["licenseCategory"],
            "dailyLimit": int(spec["dailyLimit"]),
            "unlimitedDailyRequests": bool(spec["unlimitedDailyRequests"]),
            "maxContextTokens": int(spec["maxContextTokens"]),
            "maxImages": int(spec["maxImages"]),
            "chatHistory": bool(spec["chatHistory"]),
            "experimentalProfiles": bool(spec["experimentalProfiles"]),
            "allReasoningLevels": bool(spec["allReasoningLevels"]),
            "cloudScheduleImport": bool(spec["cloudScheduleImport"]),
            "cloudHomeworkImport": bool(spec["cloudHomeworkImport"]),
            "cloudGradeImport": bool(spec["cloudGradeImport"]),
            "premiumWidgets": bool(spec["premiumWidgets"]),
            "advancedWidgetCustomization": bool(spec["advancedWidgetCustomization"]),
            "developerKeyActive": dev_key_active,
            "developerKeyPrefix": dev_key_prefix,
            "developerActivatedAtEpochMs": dev_activated_at,
            "source": best_source,
            "expiresAtEpochMs": best_expires,
        }

    def get_subscription_status(self, user_id: str) -> dict[str, Any]:
        with self.db.transaction() as conn:
            ent = self.reconcile_entitlements(conn, user_id)
            day = utc_day_key(self._clock())
            used_row = conn.fetchone(
                "SELECT COUNT(*) AS cnt FROM ai_usage WHERE user_id = ? AND day_utc = ?",
                (user_id, day),
            )
            used_today = int(used_row["cnt"]) if used_row else 0
            active_sub = conn.fetchone(
                """
                SELECT id, tier, status, provider, activated_at, expires_at, canceled_at, auto_renew
                FROM subscriptions
                WHERE user_id = ?
                ORDER BY updated_at DESC
                LIMIT 1
                """,
                (user_id,),
            )
            payments = conn.fetchall(
                """
                SELECT id, provider, external_payment_id, amount_minor, currency, status, tier, created_at
                FROM payments
                WHERE user_id = ?
                ORDER BY created_at DESC
                LIMIT 20
                """,
                (user_id,),
            )
            events = conn.fetchall(
                """
                SELECT id, event_type, from_tier, to_tier, provider, created_at
                FROM subscription_events
                WHERE user_id = ?
                ORDER BY created_at DESC
                LIMIT 20
                """,
                (user_id,),
            )

        daily_limit = ent["dailyLimit"]
        unlimited = ent["unlimitedDailyRequests"]
        remaining = -1 if unlimited else max(0, daily_limit - used_today)
        return {
            "entitlement": ent,
            "developerKey": {
                "active": bool(ent.get("developerKeyActive", False)),
                "keyPrefix": ent.get("developerKeyPrefix", ""),
                "activatedAtEpochMs": int(ent.get("developerActivatedAtEpochMs") or 0),
                "isAdmin": False,
            },
            "quota": {
                "tier": ent["tier"],
                "licenseCategory": ent["licenseCategory"],
                "usedToday": used_today,
                "dailyLimit": daily_limit,
                "remainingToday": remaining,
                "unlimitedDailyRequests": unlimited,
                "resetAtEpochMs": next_utc_midnight_ms(self._clock()),
                "serverTimeEpochMs": self._now_ms(),
                "maxContextTokens": ent["maxContextTokens"],
                "maxImages": ent["maxImages"],
                "chatHistory": ent["chatHistory"],
                "experimentalProfiles": ent["experimentalProfiles"],
                "allReasoningLevels": ent["allReasoningLevels"],
                "cloudScheduleImport": ent["cloudScheduleImport"],
                "cloudHomeworkImport": ent["cloudHomeworkImport"],
                "cloudGradeImport": ent["cloudGradeImport"],
                "premiumWidgets": ent["premiumWidgets"],
                "advancedWidgetCustomization": ent["advancedWidgetCustomization"],
                "developerKeyActive": bool(ent.get("developerKeyActive", False)),
            },
            "activeSubscription": (
                {
                    "id": active_sub["id"],
                    "tier": active_sub["tier"],
                    "status": active_sub["status"],
                    "provider": active_sub["provider"],
                    "activatedAtEpochMs": active_sub["activated_at"],
                    "expiresAtEpochMs": active_sub["expires_at"],
                    "canceledAtEpochMs": active_sub["canceled_at"],
                    "autoRenew": bool(active_sub["auto_renew"]),
                }
                if active_sub
                else None
            ),
            "paymentProviderConfigured": self.payment_adapter.is_configured(),
            "paymentProvider": self.payment_adapter.provider_name(),
            "plans": self.plans_catalog(),
            "payments": [
                {
                    "id": p["id"],
                    "provider": p["provider"],
                    "externalPaymentId": p["external_payment_id"],
                    "amountMinor": p["amount_minor"],
                    "currency": p["currency"],
                    "status": p["status"],
                    "tier": p["tier"],
                    "createdAtEpochMs": p["created_at"],
                }
                for p in payments
            ],
            "history": [
                {
                    "id": e["id"],
                    "eventType": e["event_type"],
                    "fromTier": e["from_tier"],
                    "toTier": e["to_tier"],
                    "provider": e["provider"],
                    "createdAtEpochMs": e["created_at"],
                }
                for e in events
            ],
        }

    def verify_and_activate_purchase(
        self,
        user_id: str,
        provider: str,
        purchase_token: str,
        product_id: str,
    ) -> dict[str, Any]:
        verified = self.payment_adapter.verify_purchase(provider, purchase_token, product_id)
        tier = verified.tier.upper()
        if tier not in PAID_TIERS:
            raise PaymentProviderError(f"Неподдерживаемый тариф подписки: {tier}", 400, "invalid_tier")

        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            dup = conn.fetchone(
                "SELECT id, user_id FROM payments WHERE external_payment_id = ?",
                (verified.external_payment_id,),
            )
            if dup:
                if dup["user_id"] != user_id:
                    raise PaymentProviderError("Эта покупка уже привязана к другому аккаунту.", 409, "purchase_owned_by_other")
                return self.get_subscription_status(user_id)

            prev_ent = self.reconcile_entitlements(conn, user_id)
            sub_id = str(uuid.uuid4())
            conn.execute(
                """
                INSERT INTO subscriptions(
                    id, user_id, tier, status, provider, provider_subscription_id,
                    activated_at, expires_at, canceled_at, auto_renew, created_at, updated_at
                ) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, NULL, ?, ?, ?)
                """,
                (
                    sub_id,
                    user_id,
                    tier,
                    verified.provider,
                    verified.provider_subscription_id,
                    now_ms,
                    verified.expires_at_ms,
                    1 if verified.auto_renew else 0,
                    now_ms,
                    now_ms,
                ),
            )
            conn.execute(
                """
                INSERT INTO payments(
                    id, user_id, subscription_id, provider, external_payment_id,
                    amount_minor, currency, status, tier, verification_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'SUCCEEDED', ?, ?, ?, ?)
                """,
                (
                    str(uuid.uuid4()),
                    user_id,
                    sub_id,
                    verified.provider,
                    verified.external_payment_id,
                    verified.amount_minor,
                    verified.currency,
                    tier,
                    json.dumps(verified.raw, ensure_ascii=False),
                    now_ms,
                    now_ms,
                ),
            )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'ACTIVATED', ?, ?, ?, ?, ?)
                """,
                (
                    str(uuid.uuid4()),
                    user_id,
                    prev_ent["tier"],
                    tier,
                    verified.provider,
                    json.dumps({"subscriptionId": sub_id, "externalPaymentId": verified.external_payment_id}),
                    now_ms,
                ),
            )
            self.reconcile_entitlements(conn, user_id)

        return self.get_subscription_status(user_id)

    def cancel_subscription(self, user_id: str) -> dict[str, Any]:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            sub = conn.fetchone(
                """
                SELECT id, tier, provider, expires_at
                FROM subscriptions
                WHERE user_id = ? AND status = 'ACTIVE' AND tier IN ('LITE', 'PRO', 'ULTRA')
                ORDER BY updated_at DESC
                LIMIT 1
                """,
                (user_id,),
            )
            if not sub:
                raise PaymentProviderError("Активная платная подписка не найдена.", 404, "no_active_subscription")
            conn.execute(
                """
                UPDATE subscriptions
                SET status = 'CANCELED_ACTIVE_UNTIL_END', auto_renew = 0, canceled_at = ?, updated_at = ?
                WHERE id = ?
                """,
                (now_ms, now_ms, sub["id"]),
            )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'CANCELED', ?, ?, ?, ?, ?)
                """,
                (
                    str(uuid.uuid4()),
                    user_id,
                    sub["tier"],
                    sub["tier"],
                    sub["provider"],
                    json.dumps({"subscriptionId": sub["id"], "activeUntil": sub["expires_at"]}),
                    now_ms,
                ),
            )
            self.reconcile_entitlements(conn, user_id)
        return self.get_subscription_status(user_id)

    def process_refund(self, external_payment_id: str, reason: str = "refunded") -> dict[str, Any]:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            payment = conn.fetchone(
                "SELECT id, user_id, subscription_id, tier, provider FROM payments WHERE external_payment_id = ?",
                (external_payment_id,),
            )
            if not payment:
                raise PaymentProviderError("Платёж не найден.", 404, "payment_not_found")
            user_id = str(payment["user_id"])
            conn.execute(
                "UPDATE payments SET status = 'REFUNDED', updated_at = ? WHERE id = ?",
                (now_ms, payment["id"]),
            )
            if payment["subscription_id"]:
                conn.execute(
                    "UPDATE subscriptions SET status = 'REFUNDED', auto_renew = 0, canceled_at = ?, updated_at = ? WHERE id = ?",
                    (now_ms, now_ms, payment["subscription_id"]),
                )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'REFUNDED', ?, 'FREE', ?, ?, ?)
                """,
                (
                    str(uuid.uuid4()),
                    user_id,
                    payment["tier"],
                    payment["provider"],
                    json.dumps({"externalPaymentId": external_payment_id, "reason": reason}),
                    now_ms,
                ),
            )
            ent = self.reconcile_entitlements(conn, user_id)
        return {"userId": user_id, "entitlement": ent}

    def _lock_ai_account(self, conn: DbConnection, user_id: str) -> None:
        if self.db.dialect == "postgresql":
            conn.fetchone("SELECT id FROM users WHERE id = ? FOR UPDATE", (user_id,))

    def reserve_ai_operation(
        self, user_id: str, request_id: str, fingerprint: str,
        requires_experimental_profile: bool = False, replay_pending: bool = False,
    ) -> int | None:
        """Return the lease deadline, or None for a previously committed operation."""
        if not request_id or len(request_id) > 80:
            raise PaymentProviderError("Некорректный идентификатор операции.", 400, "invalid_request_id")
        with self.db.transaction() as conn:
            self._lock_ai_account(conn, user_id)
            ent = self.reconcile_entitlements(conn, user_id)
            if requires_experimental_profile and not ent["experimentalProfiles"]:
                raise PaymentProviderError("Профиль недоступен на текущем тарифе.", 403, "profile_tier_locked")
            now_ms = self._now_ms()
            day = utc_day_key(self._clock())
            conn.execute(
                "DELETE FROM ai_operation_reservations WHERE user_id = ? AND committed = 0 AND expires_at <= ?",
                (user_id, now_ms),
            )
            previous = conn.fetchone(
                "SELECT * FROM ai_operation_reservations WHERE user_id = ? AND request_id = ?",
                (user_id, request_id),
            )
            if previous:
                if previous["fingerprint"] != fingerprint:
                    raise PaymentProviderError("Идентификатор уже используется.", 409, "request_id_conflict")
                if previous["committed"]:
                    return None
                if replay_pending:
                    return int(previous["expires_at"])
                raise PaymentProviderError("Запрос уже выполняется.", 409, "request_in_progress")
            old = conn.fetchone("SELECT id FROM ai_usage WHERE user_id = ? AND request_id = ?", (user_id, request_id))
            if old:
                return None
            if not ent["unlimitedDailyRequests"]:
                counts = conn.fetchone(
                    """SELECT
                        (SELECT COUNT(*) FROM ai_usage WHERE user_id = ? AND day_utc = ?) +
                        (SELECT COUNT(*) FROM ai_operation_reservations
                         WHERE user_id = ? AND day_utc = ? AND committed = 0) AS cnt""",
                    (user_id, day, user_id, day),
                )
                if int(counts["cnt"]) >= ent["dailyLimit"]:
                    raise PaymentProviderError(
                        "Дневной лимит ИИ исчерпан. Запросы станут доступны после обновления лимита.",
                        429, "daily_quota_exceeded",
                    )
            lease = now_ms + 900_000
            conn.execute(
                """INSERT INTO ai_operation_reservations(user_id, request_id, fingerprint, day_utc, expires_at)
                   VALUES (?, ?, ?, ?, ?)""",
                (user_id, request_id, fingerprint, day, lease),
            )
            return lease

    def finish_ai_operation(
        self, user_id: str, request_id: str, lease: int, fingerprint: str,
        success: bool, model_id: str,
    ) -> None:
        with self.db.transaction() as conn:
            self._lock_ai_account(conn, user_id)
            operation = conn.fetchone(
                "SELECT * FROM ai_operation_reservations WHERE user_id = ? AND request_id = ?",
                (user_id, request_id),
            )
            if operation is None or operation["fingerprint"] != fingerprint or operation["expires_at"] != lease:
                if success:
                    raise PaymentProviderError("Операция распознавания истекла. Повторите запрос.", 409, "request_expired")
                return
            if operation["committed"]:
                return
            if not success:
                conn.execute("DELETE FROM ai_operation_reservations WHERE user_id = ? AND request_id = ?", (user_id, request_id))
                return
            if self._now_ms() >= lease:
                raise PaymentProviderError("Операция распознавания истекла. Повторите запрос.", 409, "request_expired")
            conn.execute(
                """INSERT INTO ai_usage(user_id, day_utc, request_id, profile_id, model_id, created_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                (user_id, operation["day_utc"], f"{user_id}:{request_id}", model_id, model_id, self._now_ms()),
            )
            conn.execute(
                "UPDATE ai_operation_reservations SET committed = 1 WHERE user_id = ? AND request_id = ?",
                (user_id, request_id),
            )

    def check_and_record_ai_usage(
        self,
        user_id: str,
        request_id: str,
        profile_id: str,
        model_id: str,
        reasoning_level: str,
        requires_experimental_profile: bool = False,
        input_tokens: int = 0,
        output_tokens: int = 0,
        cost_usd: float = 0.0,
    ) -> dict[str, Any]:
        """
        Strict server-side enforcement of tier access & daily AI request quota.
        Idempotent by `request_id` (retries for same turn do not double-charge!).
        """
        now_ms = self._now_ms()
        day = utc_day_key(self._clock())
        clean_req = (request_id or "").strip() or str(uuid.uuid4())

        with self.db.transaction() as conn:
            self._lock_ai_account(conn, user_id)
            ent = self.reconcile_entitlements(conn, user_id)
            if requires_experimental_profile and not ent["experimentalProfiles"]:
                raise PaymentProviderError(
                    "Выбранный AI-профиль недоступен на текущем тарифе. Используйте режим Auto или обновите подписку.",
                    403,
                    "profile_tier_locked",
                )

            existing = conn.fetchone(
                "SELECT id FROM ai_usage WHERE user_id = ? AND request_id IN (?, ?)",
                (user_id, clean_req, f"{user_id}:{clean_req}"),
            )
            used_row = conn.fetchone(
                "SELECT COUNT(*) AS cnt FROM ai_usage WHERE user_id = ? AND day_utc = ?",
                (user_id, day),
            )
            used_today = int(used_row["cnt"]) if used_row else 0

            if existing is None:
                if not ent["unlimitedDailyRequests"] and used_today >= ent["dailyLimit"]:
                    raise PaymentProviderError(
                        f"Дневной лимит облачных запросов исчерпан ({used_today}/{ent['dailyLimit']}).",
                        429,
                        "daily_quota_exceeded",
                    )
                conn.execute(
                    """
                    INSERT INTO ai_usage(
                        user_id, day_utc, request_id, profile_id, model_id,
                        reasoning_level, input_tokens, output_tokens, cost_usd, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        user_id,
                        day,
                        f"{user_id}:{clean_req}",
                        profile_id[:80],
                        model_id[:80],
                        reasoning_level[:32],
                        max(0, int(input_tokens)),
                        max(0, int(output_tokens)),
                        max(0.0, float(cost_usd)),
                        now_ms,
                    ),
                )
                used_today += 1

        remaining = -1 if ent["unlimitedDailyRequests"] else max(0, ent["dailyLimit"] - used_today)
        return {
            "tier": ent["tier"],
            "usedToday": used_today,
            "dailyLimit": ent["dailyLimit"],
            "remainingToday": remaining,
            "unlimitedDailyRequests": ent["unlimitedDailyRequests"],
            "resetAtEpochMs": next_utc_midnight_ms(self._clock()),
        }

    # ================= SERVER-AUTHORITATIVE DEVELOPER KEYS & PROMOS =================

    def generate_developer_keys(
        self,
        count: int = 20,
        label: str = "",
        max_activations: int = 1,
        expires_at_ms: int | None = None,
    ) -> tuple[str, list[dict[str, Any]]]:
        clamped = max(1, min(100, int(count)))
        batch_label = (label or "").strip()[:80] or f"batch_{int(self._clock())}_{secrets.token_hex(3)}"
        now_ms = self._now_ms()
        created: list[dict[str, Any]] = []
        with self.db.transaction() as conn:
            for _ in range(clamped):
                raw_key = generate_developer_key_code()
                salt = secrets.token_hex(16)
                key_hash = hash_salted_code(raw_key, salt)
                key_id = f"dk_{secrets.token_hex(8)}"
                prefix = mask_developer_key(raw_key)
                conn.execute(
                    """
                    INSERT INTO developer_keys(
                        id, key_prefix, salt, key_hash, label, active, revoked,
                        expires_at, max_activations, activation_count, created_at
                    ) VALUES (?, ?, ?, ?, ?, 1, 0, ?, ?, 0, ?)
                    """,
                    (key_id, prefix, salt, key_hash, batch_label, expires_at_ms, max(1, int(max_activations)), now_ms),
                )
                created.append({"id": key_id, "key": raw_key, "masked": prefix, "salt": salt, "keyHash": key_hash})
        return batch_label, created

    def register_developer_key_hash(
        self,
        key_id: str,
        key_prefix: str,
        salt: str,
        key_hash: str,
        label: str = "",
        expires_at_ms: int | None = None,
    ) -> None:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            exists = conn.fetchone("SELECT id FROM developer_keys WHERE id = ? OR key_hash = ?", (key_id, key_hash))
            if exists:
                return
            conn.execute(
                """
                INSERT INTO developer_keys(
                    id, key_prefix, salt, key_hash, label, active, revoked,
                    expires_at, max_activations, activation_count, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, 0, ?, 1, 0, ?)
                """,
                (key_id, key_prefix, salt, key_hash, label[:80], expires_at_ms, now_ms),
            )

    def list_developer_keys(self) -> list[dict[str, Any]]:
        with self.db.read() as conn:
            rows = conn.fetchall(
                """
                SELECT id, key_prefix, label, active, revoked, revoked_at, revoked_reason,
                       expires_at, max_activations, activation_count,
                       activated_by_user_id, activated_at, created_at
                FROM developer_keys
                ORDER BY created_at DESC
                """
            )
        return [
            {
                "id": r["id"],
                "masked": r["key_prefix"],
                "batchId": r["label"],
                "createdAt": r["created_at"],
                "bound": r["activated_by_user_id"] is not None,
                "boundUserId": r["activated_by_user_id"],
                "activatedAt": r["activated_at"],
                "revoked": bool(r["revoked"]),
                "revokedAt": r["revoked_at"],
                "revokedReason": r["revoked_reason"],
            }
            for r in rows
        ]

    def activate_developer_key(
        self,
        user_id: str,
        raw_key: str,
        idempotency_key: str = "",
        client_ip: str = "",
        device_id: str = "",
    ) -> tuple[int, dict[str, Any]]:
        now_ms = self._now_ms()
        cutoff_ms = now_ms - DEV_KEY_RATE_WINDOW_MS
        actor = f"user:{user_id}"
        ip_actor = f"ip:{client_ip or 'unknown'}"
        idem = (idempotency_key or "").strip()[:128]
        idem_pk = f"{user_id}:{idem}" if idem else ""

        with self.db.transaction() as conn:
            user = conn.fetchone("SELECT id FROM users WHERE id = ?", (user_id,))
            if not user:
                return 404, {"error": "user_not_found", "message": "Аккаунт не найден."}

            if idem_pk:
                cached = conn.fetchone(
                    "SELECT response_json FROM dev_key_idempotency WHERE request_id = ? AND user_id = ?",
                    (idem_pk, user_id),
                )
                if cached:
                    parsed = json.loads(cached["response_json"])
                    return int(parsed.get("status", 200)), parsed.get("body", {})

            fail_user = int(
                conn.fetchone(
                    "SELECT COUNT(*) AS c FROM dev_key_attempts WHERE actor_key = ? AND success = 0 AND attempted_at >= ?",
                    (actor, cutoff_ms),
                )["c"]
            )
            fail_ip = int(
                conn.fetchone(
                    "SELECT COUNT(*) AS c FROM dev_key_attempts WHERE actor_key = ? AND success = 0 AND attempted_at >= ?",
                    (ip_actor, cutoff_ms),
                )["c"]
            )
            if fail_user >= DEV_KEY_MAX_FAILS_PER_WINDOW or fail_ip >= DEV_KEY_MAX_FAILS_PER_WINDOW * 2:
                return 429, {
                    "error": "rate_limited",
                    "message": "Слишком много неудачных попыток активации ключа. Повторите через 15 минут.",
                    "retryAfterSeconds": DEV_KEY_RATE_WINDOW_MS // 1000,
                }

            def save_idem(status_code: int, payload: dict[str, Any]) -> tuple[int, dict[str, Any]]:
                if idem_pk:
                    conn.execute(
                        "DELETE FROM dev_key_idempotency WHERE request_id = ?",
                        (idem_pk,),
                    )
                    conn.execute(
                        "INSERT INTO dev_key_idempotency(request_id, user_id, response_json, created_at) VALUES (?, ?, ?, ?)",
                        (idem_pk, user_id, json.dumps({"status": status_code, "body": payload}, ensure_ascii=False), now_ms),
                    )
                return status_code, payload

            norm = normalize_access_code(raw_key)
            if not norm.startswith("SF-DEV-") or len(norm) < 18:
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (ip_actor, now_ms))
                return 400, {"error": "invalid_format", "message": "Неверный формат ключа разработчика."}

            rows = conn.fetchall(
                """
                SELECT id, key_prefix, salt, key_hash, active, revoked, expires_at,
                       max_activations, activation_count, activated_by_user_id, activated_at
                FROM developer_keys
                """
            )
            matched = None
            for row in rows:
                candidate = hash_salted_code(norm, row["salt"])
                if hmac.compare_digest(candidate, row["key_hash"]):
                    matched = row
                    break

            # Seamless legacy DB bridge for keys generated before v1.8 unification
            if matched is None and self.legacy_dev_key_bridge is not None:
                bridged = self.legacy_dev_key_bridge(norm, user_id)
                if bridged is not None:
                    if bridged.get("error"):
                        conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                        return save_idem(int(bridged["status"]), {"error": bridged["error"], "message": bridged["message"]})
                    conn.execute(
                        """
                        INSERT INTO developer_keys(
                            id, key_prefix, salt, key_hash, label, active, revoked,
                            expires_at, max_activations, activation_count,
                            activated_by_user_id, activated_device_id, activated_at, created_at
                        ) VALUES (?, ?, ?, ?, ?, 1, 0, NULL, 1, 1, ?, ?, ?, ?)
                        """,
                        (
                            bridged["id"],
                            bridged["keyPrefix"],
                            bridged["salt"],
                            bridged["keyHash"],
                            bridged.get("batchId", "legacy_bridge"),
                            user_id,
                            device_id[:120],
                            now_ms,
                            now_ms,
                        ),
                    )
                    conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 1)", (actor, now_ms))
                    conn.execute(
                        """
                        INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                        VALUES (?, ?, 'DEVELOPER_KEY_ACTIVATED', 'FREE', 'DEVELOPER', 'developer_key', ?, ?)
                        """,
                        (str(uuid.uuid4()), user_id, json.dumps({"keyId": bridged["id"], "prefix": bridged["keyPrefix"]}), now_ms),
                    )
                    self.reconcile_entitlements(conn, user_id)
                    matched = conn.fetchone("SELECT * FROM developer_keys WHERE id = ?", (bridged["id"],))

            if matched is None:
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (ip_actor, now_ms))
                return save_idem(404, {"error": "invalid_developer_key", "message": "Ключ не найден или введён неверно."})

            if int(matched["revoked"]) != 0 or int(matched["active"]) == 0:
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                return save_idem(403, {"error": "developer_key_revoked", "message": "Этот ключ отозван сервером."})

            if matched["expires_at"] is not None and int(matched["expires_at"]) <= now_ms:
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                return save_idem(403, {"error": "developer_key_expired", "message": "Срок действия ключа истёк."})

            already_same_user = matched["activated_by_user_id"] == user_id
            if matched["activated_by_user_id"] is not None and not already_same_user:
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 0)", (actor, now_ms))
                return save_idem(409, {"error": "developer_key_already_bound", "message": "Этот ключ уже привязан к другому аккаунту."})

            if not already_same_user:
                prev_ent = self.reconcile_entitlements(conn, user_id)
                conn.execute(
                    """
                    UPDATE developer_keys
                    SET activated_by_user_id = ?, activated_device_id = ?, activated_at = ?,
                        activation_count = activation_count + 1
                    WHERE id = ? AND activated_by_user_id IS NULL AND revoked = 0 AND active = 1
                    """,
                    (user_id, device_id[:120], now_ms, matched["id"]),
                )
                conn.execute("INSERT INTO dev_key_attempts(actor_key, attempted_at, success) VALUES (?, ?, 1)", (actor, now_ms))
                conn.execute(
                    """
                    INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                    VALUES (?, ?, 'DEVELOPER_KEY_ACTIVATED', ?, 'DEVELOPER', 'developer_key', ?, ?)
                    """,
                    (str(uuid.uuid4()), user_id, prev_ent["tier"], json.dumps({"keyId": matched["id"], "prefix": matched["key_prefix"]}), now_ms),
                )
                activated_ms = now_ms
            else:
                activated_ms = int(matched["activated_at"] or now_ms)

            self.reconcile_entitlements(conn, user_id)

        sub_status = self.get_subscription_status(user_id)
        payload = {
            "ok": True,
            "tier": "DEVELOPER",
            "licenseCategory": "Developer",
            "isDeveloper": True,
            "isAdmin": False,
            "keyPrefix": matched["key_prefix"],
            "activatedAtEpochMs": activated_ms,
            "message": (
                "Полный безлимитный доступ уже активен для вашего аккаунта."
                if already_same_user
                else "Ключ успешно активирован: открыт безлимитный доступ ко всем возможностям приложения."
            ),
            "entitlement": sub_status["entitlement"],
            "quota": sub_status["quota"],
        }
        if idem_pk:
            with self.db.transaction() as conn:
                conn.execute("DELETE FROM dev_key_idempotency WHERE request_id = ?", (idem_pk,))
                conn.execute(
                    "INSERT INTO dev_key_idempotency(request_id, user_id, response_json, created_at) VALUES (?, ?, ?, ?)",
                    (idem_pk, user_id, json.dumps({"status": 200, "body": payload}, ensure_ascii=False), now_ms),
                )
        return 200, payload

    def get_developer_key_status(self, user_id: str) -> dict[str, Any]:
        sub_status = self.get_subscription_status(user_id)
        ent = sub_status["entitlement"]
        dev = sub_status["developerKey"]
        with self.db.read() as conn:
            revoked_row = conn.fetchone(
                """
                SELECT revoked_at, revoked_reason FROM developer_keys
                WHERE activated_by_user_id = ? AND revoked = 1
                ORDER BY revoked_at DESC LIMIT 1
                """,
                (user_id,),
            )
        active = bool(dev.get("active", False)) and ent["tier"] == "DEVELOPER"
        return {
            "active": active,
            "tier": ent["tier"],
            "licenseCategory": ent["licenseCategory"],
            "isDeveloper": active,
            "isAdmin": False,
            "keyPrefix": dev.get("keyPrefix", ""),
            "activatedAtEpochMs": int(dev.get("activatedAtEpochMs") or 0),
            "revoked": revoked_row is not None and not active,
            "revokedReason": revoked_row["revoked_reason"] if (revoked_row and not active) else None,
            "entitlement": ent,
            "quota": sub_status["quota"],
        }

    def revoke_developer_key(self, key_id: str = "", user_id: str = "", reason: str = "revoked_by_admin") -> dict[str, Any]:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            if key_id:
                row = conn.fetchone("SELECT id, activated_by_user_id FROM developer_keys WHERE id = ?", (key_id,))
            elif user_id:
                row = conn.fetchone(
                    "SELECT id, activated_by_user_id FROM developer_keys WHERE activated_by_user_id = ? AND revoked = 0 LIMIT 1",
                    (user_id,),
                )
            else:
                raise PaymentProviderError("Укажите keyId или userId.", 400, "missing_target")
            if not row:
                raise PaymentProviderError("Ключ не найден.", 404, "developer_key_not_found")
            conn.execute(
                "UPDATE developer_keys SET revoked = 1, active = 0, revoked_at = ?, revoked_reason = ? WHERE id = ?",
                (now_ms, reason[:120], row["id"]),
            )
            bound_uid = row["activated_by_user_id"]
            if bound_uid:
                conn.execute(
                    """
                    INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                    VALUES (?, ?, 'DEVELOPER_KEY_REVOKED', 'DEVELOPER', 'FREE', 'admin', ?, ?)
                    """,
                    (str(uuid.uuid4()), bound_uid, json.dumps({"keyId": row["id"], "reason": reason[:120]}), now_ms),
                )
                self.reconcile_entitlements(conn, bound_uid)
        return {"ok": True, "keyId": row["id"], "revokedAt": now_ms // 1000, "revokedAtEpochMs": now_ms}

    def create_promo_code(self, code: str, tier: str = "LIFETIME", max_uses: int = 1) -> str:
        norm = normalize_access_code(code)
        salt = secrets.token_hex(16)
        code_hash = hash_salted_code(norm, salt)
        promo_id = f"pr_{secrets.token_hex(8)}"
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            conn.execute(
                """
                INSERT INTO promo_codes(id, salt, code_hash, tier, max_uses, used_count, active, created_at)
                VALUES (?, ?, ?, ?, ?, 0, 1, ?)
                """,
                (promo_id, salt, code_hash, tier.upper(), max(1, int(max_uses)), now_ms),
            )
        return promo_id

    def redeem_promo(self, user_id: str, raw_code: str) -> tuple[int, dict[str, Any]]:
        norm = normalize_access_code(raw_code)
        if len(norm) < 8:
            return 400, {"error": "invalid_code", "message": "Неверный формат промокода."}
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            rows = conn.fetchall("SELECT id, salt, code_hash, tier, max_uses, used_count, expires_at, active, redeemed_by FROM promo_codes")
            matched = None
            for r in rows:
                if hmac.compare_digest(hash_salted_code(norm, r["salt"]), r["code_hash"]):
                    matched = r
                    break
            granted_tier = None
            if matched is not None:
                if int(matched["active"]) == 0 or (matched["expires_at"] is not None and int(matched["expires_at"]) <= now_ms):
                    return 403, {"error": "promo_expired", "message": "Срок действия промокода истёк."}
                if int(matched["used_count"]) >= int(matched["max_uses"]):
                    return 409, {"error": "promo_already_used", "message": "Этот промокод уже был использован."}
                conn.execute(
                    "UPDATE promo_codes SET used_count = used_count + 1, redeemed_by = ?, redeemed_at = ? WHERE id = ?",
                    (user_id, now_ms, matched["id"]),
                )
                granted_tier = str(matched["tier"]).upper()
            elif self.legacy_promo_bridge is not None:
                bridged = self.legacy_promo_bridge(norm, user_id)
                if bridged is None:
                    return 404, {"error": "promo_not_found", "message": "Промокод не найден или введён неверно."}
                if bridged.get("error"):
                    return int(bridged["status"]), {"error": bridged["error"], "message": bridged["message"]}
                granted_tier = str(bridged["tier"]).upper()
            else:
                return 404, {"error": "promo_not_found", "message": "Промокод не найден или введён неверно."}

            if granted_tier not in self.tiers:
                granted_tier = "LIFETIME"
            prev_ent = self.reconcile_entitlements(conn, user_id)
            conn.execute(
                """
                INSERT INTO subscriptions(
                    id, user_id, tier, status, provider, provider_subscription_id,
                    activated_at, expires_at, canceled_at, auto_renew, created_at, updated_at
                ) VALUES (?, ?, ?, 'ACTIVE', 'promo', ?, ?, NULL, NULL, 0, ?, ?)
                """,
                (str(uuid.uuid4()), user_id, granted_tier, f"promo:{now_ms}", now_ms, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO subscription_events(id, user_id, event_type, from_tier, to_tier, provider, details_json, created_at)
                VALUES (?, ?, 'PROMO_REDEEMED', ?, ?, 'promo', '{}', ?)
                """,
                (str(uuid.uuid4()), user_id, prev_ent["tier"], granted_tier, now_ms),
            )
            self.reconcile_entitlements(conn, user_id)

        sub_status = self.get_subscription_status(user_id)
        ent = sub_status["entitlement"]
        return 200, {
            "ok": True,
            "tier": ent["tier"],
            "licenseCategory": ent["licenseCategory"],
            "message": f"Доступ «{ent['licenseCategory']}» успешно активирован.",
            "entitlement": ent,
            "quota": sub_status["quota"],
        }
