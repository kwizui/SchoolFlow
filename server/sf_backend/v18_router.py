"""
Skull Flow 1.9 Beta Modular Cloud Router (backwards-compatible with 1.8.x).

Exposes:
- Skull Flow Account 1.0 & Auth:
    GET  /v1/auth/username/check?username=...
    POST /v1/auth/register-account
    POST /v1/auth/password/register  (v1.8 compatible)
    POST /v1/auth/password/login
    POST /v1/auth/google/nonce
    POST /v1/auth/google
    POST /v1/auth/refresh
    POST /v1/auth/logout
    GET  /v1/auth/sessions
    DELETE /v1/auth/sessions/<session_id>
    POST /v1/auth/password/change
    POST /v1/auth/password/reset/request
    POST /v1/auth/password/reset/confirm
    POST /v1/account/link-google
    PATCH/PUT /v1/account/profile
    POST /v1/account/username
- Account, Sync, Subscriptions & Cloud AI (1.8 preserved)
- Friends & Blocking:
    GET  /v1/users/lookup?username=...
    GET  /v1/friends
    GET  /v1/friends/requests
    POST /v1/friends/requests
    POST /v1/friends/requests/<id>/accept|decline|cancel
    GET  /v1/friends/<friend_id>/profile
    DELETE /v1/friends/<friend_id>
    GET  /v1/blocks
    POST /v1/blocks
    DELETE /v1/blocks/<target_id>
- Messenger 1.0 (strictly separate from AI chats):
    GET  /v1/social/conversations
    POST /v1/social/conversations/direct
    PATCH/PUT /v1/social/conversations/<id>/preferences
    GET  /v1/social/conversations/<id>/messages?beforeSeq=&afterSeq=&limit=&q=
    POST /v1/social/conversations/<id>/messages
    POST /v1/social/conversations/<id>/receipts
    POST /v1/social/conversations/<id>/typing
    PATCH/PUT /v1/social/messages/<id>
    DELETE /v1/social/messages/<id>
    GET  /v1/events?sinceSeq=&limit=
- Private Media (binary upload/download handled in schoolflow_server.py; limits & signed tokens here):
    GET  /v1/social/limits
    POST /v1/media/<id>/sign
- Shared Schedule 1.0 & Shared Homework 1.0:
    POST /v1/social/academic-snapshot
    GET  /v1/friends/<friend_id>/status
    GET  /v1/friends/<friend_id>/schedule?scope=today|tomorrow|week
    GET  /v1/friends/<friend_id>/common-breaks
    GET  /v1/friends/<friend_id>/homework
- Privacy Center:
    GET  /v1/privacy
    PATCH/PUT /v1/privacy
    GET  /v1/privacy/friends/<friend_id>
    PATCH/PUT /v1/privacy/friends/<friend_id>
- Moderation & Notifications:
    POST /v1/reports
    GET  /v1/reports/mine
    POST /v1/notifications/push-token
    DELETE /v1/notifications/push-token
    GET  /v1/notifications/settings
"""

from __future__ import annotations

import os
import threading
import time
import urllib.parse
from http import HTTPStatus
from pathlib import Path
from typing import Any

from .account_service import AccountService
from .auth_service import AuthError, AuthService
from .db import DatabaseService
from .dev_service import DevServiceError, DeveloperService
from .google_auth import GoogleIdTokenVerifier
from .class_rating_service import ClassRatingError, ClassRatingService
from .security_utils import AuditLogger
from .subscription_service import PaymentProviderAdapter, PaymentProviderError, SubscriptionService
from .sync_service import SyncError, SyncService


class RateLimiter:
    """Sliding-window in-memory rate limiter (strictly keyed by IP hash or user_id)."""

    def __init__(
        self,
        max_requests: int,
        window_sec: float = 60.0,
        max_keys: int = 4096,
        clock: Any = time.time,
    ) -> None:
        self.max_requests = max_requests
        self.window_sec = window_sec
        self.max_keys = max(64, max_keys)
        self._clock = clock
        self._lock = threading.RLock()
        self._hits: dict[str, list[float]] = {}
        self._last_sweep: float = 0.0

    def _sweep_locked(self, now: float, cutoff: float) -> None:
        expired = [k for k, ts in self._hits.items() if not ts or ts[-1] < cutoff]
        for k in expired:
            del self._hits[k]
        if len(self._hits) >= self.max_keys:
            overflow = len(self._hits) - (self.max_keys // 2)
            oldest = sorted(self._hits.items(), key=lambda item: item[1][-1] if item[1] else 0.0)[:overflow]
            for k, _ in oldest:
                self._hits.pop(k, None)
        self._last_sweep = now

    def allow(self, key: str) -> bool:
        now = float(self._clock())
        cutoff = now - self.window_sec
        with self._lock:
            if len(self._hits) >= self.max_keys or (self._hits and now - self._last_sweep >= self.window_sec):
                self._sweep_locked(now, cutoff)
            hits = [t for t in self._hits.get(key, []) if t >= cutoff]
            if len(hits) >= self.max_requests:
                self._hits[key] = hits
                return False
            hits.append(now)
            self._hits[key] = hits
            return True


class V18Application:
    def __init__(
        self,
        database_url: str = "",
        sqlite_path: Path | None = None,
        token_secret: str = "",
        google_client_ids: set[str] | None = None,
        google_verifier: GoogleIdTokenVerifier | None = None,
        payment_adapter: PaymentProviderAdapter | None = None,
        clock: Any = time.time,
        handle_admin_dev_keys: bool = True,
        media_dir: Path | None = None,
        server_version: str = "2.9.2-beta",
    ) -> None:
        self.server_version = server_version
        self.db = DatabaseService(database_url=database_url, sqlite_path=sqlite_path)
        self._clock = clock
        self._activity_lock = threading.Lock()
        self._last_activity_touch_sec: dict[str, float] = {}
        self.audit = AuditLogger(self.db, clock=clock)
        if google_verifier is None:
            raw_ids = os.environ.get("GOOGLE_OAUTH_CLIENT_IDS", "") or os.environ.get("SCHOOLFLOW_GOOGLE_WEB_CLIENT_ID", "")
            client_ids = google_client_ids if google_client_ids is not None else {
                c.strip() for c in raw_ids.split(",") if c.strip()
            }
            google_verifier = GoogleIdTokenVerifier(allowed_client_ids=client_ids, clock=clock)
        is_prod = (os.environ.get("SCHOOLFLOW_ENVIRONMENT", "") or os.environ.get("SCHOOLFLOW_ENV", "")).strip().lower() == "production"
        if is_prod and not token_secret:
            raise RuntimeError("SCHOOLFLOW_TOKEN_SECRET is required in production.")
        secret = token_secret or "dev-secret"
        self.auth = AuthService(self.db, token_secret=secret, google_verifier=google_verifier, clock=clock, audit=self.audit)
        self.subscriptions = SubscriptionService(self.db, payment_adapter=payment_adapter, clock=clock)
        self.accounts = AccountService(self.db, self.subscriptions)
        self.sync = SyncService(self.db, clock=clock)
        self.class_rating = ClassRatingService(self.db, clock=clock, subscriptions=self.subscriptions)
        self.developer = DeveloperService(
            db=self.db,
            auth=self.auth,
            subscriptions=self.subscriptions,
            audit=self.audit,
            clock=clock,
        )

        self.handle_admin_dev_keys = handle_admin_dev_keys
        self.auth_limiter = RateLimiter(max_requests=int(os.environ.get("SCHOOLFLOW_AUTH_RPM", "30")), window_sec=60.0, clock=clock)
        self.api_limiter = RateLimiter(max_requests=int(os.environ.get("SCHOOLFLOW_API_RPM", "240")), window_sec=60.0, clock=clock)
        self.social_write_limiter = RateLimiter(max_requests=int(os.environ.get("SCHOOLFLOW_SOCIAL_RPM", "120")), window_sec=60.0, clock=clock)

    def _touch_user_activity(self, user_id: str, force: bool = False) -> None:
        now_sec = float(self._clock())
        with self._activity_lock:
            prev = self._last_activity_touch_sec.get(user_id, 0.0)
            if not force and (now_sec - prev) < 45.0:
                return
            self._last_activity_touch_sec[user_id] = now_sec
        now_ms = int(now_sec * 1000)
        try:
            with self.db.transaction() as conn:
                conn.execute(
                    "UPDATE user_profiles SET last_active_at = ? WHERE user_id = ?",
                    (now_ms, user_id),
                )
        except Exception:
            pass

    def _bearer_token(self, headers: Any) -> str:
        raw = str(headers.get("Authorization") or "").strip()
        if raw.lower().startswith("bearer "):
            return raw[7:].strip()
        return ""

    def authenticate(self, headers: Any) -> dict[str, Any]:
        token = self._bearer_token(headers)
        if not token:
            raise AuthError("Требуется авторизация.", 401, "missing_token")
        principal = self.auth.verify_access_token(token)
        self._touch_user_activity(principal["userId"])
        return principal

    def authenticate_token_string(self, raw_token: str) -> dict[str, Any]:
        token = (raw_token or "").strip()
        if not token:
            raise AuthError("Требуется авторизация.", 401, "missing_token")
        return self.auth.verify_access_token(token)

    def try_authenticate(self, headers: Any) -> dict[str, Any] | None:
        token = self._bearer_token(headers)
        if not token or token.count(".") != 2:
            return None
        try:
            return self.auth.verify_access_token(token)
        except AuthError:
            return None

    def health_metadata(self) -> dict[str, Any]:
        return {
            "environment": self.developer.environment_name(),
            "devEndpointsEnabled": self.developer.dev_endpoints_enabled(),
            "databaseDialect": self.db.dialect,
            "schemaVersion": self.db.schema_version(),
            "googleSignInConfigured": self.auth.google_verifier.is_configured(),
            "paymentProviderConfigured": self.subscriptions.payment_adapter.is_configured(),
            "fcmPushConfigured": False,
            "syncEnabled": True,
            "socialEnabled": False,
            "voiceCallsEnabled": False,
            "voiceCallPushConfigured": False,
            "websocketEnabled": False,
            "activeRealtimeConnections": 0,
        }

    def _attach_login_metadata(self, res: dict[str, Any]) -> dict[str, Any]:
        uid = res["user"]["id"]
        sub = self.subscriptions.get_subscription_status(uid)
        res["entitlement"] = sub["entitlement"]
        res["developerKey"] = sub["developerKey"]
        res["quota"] = sub["quota"]
        res["subscription"] = sub["activeSubscription"]
        res["sync"] = self.sync.get_state(uid)
        return res

    def handle(
        self,
        method: str,
        raw_path: str,
        headers: Any,
        body: dict[str, Any] | None,
        client_ip: str,
        is_admin: bool = False,
        secure_transport: bool = False,
    ) -> tuple[int, dict[str, Any]] | None:
        parsed = urllib.parse.urlsplit(raw_path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        payload = body if isinstance(body, dict) else {}

        try:
            if path.startswith("/v1/dev/") and not self.developer.dev_endpoints_enabled():
                return int(HTTPStatus.FORBIDDEN), {"error": "dev_environment_required", "message": "Требуется окружение Development."}
            # ================= AUTHENTICATION & SKULL FLOW ACCOUNT 1.0 =================
            if method == "GET" and path == "/v1/auth/username/check":
                if not self.auth_limiter.allow(f"uname:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много проверок. Подождите минуту."}
                raw_u = (qs.get("username") or [""])[0]
                return int(HTTPStatus.OK), self.auth.check_username_availability(raw_u)

            if method == "POST" and path == "/v1/auth/register-account":
                if not self.auth_limiter.allow(f"regacc:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много попыток регистрации. Повторите через минуту."}
                res = self.auth.register_skullflow_account(
                    username=str(payload.get("username") or payload.get("login") or ""),
                    password=str(payload.get("password") or ""),
                    password_confirm=payload.get("passwordConfirm"),
                    display_name=str(payload.get("displayName") or ""),
                    bio=str(payload.get("bio") or ""),
                    recovery_email=str(payload.get("recoveryEmail") or ""),
                    timezone_id=str(payload.get("timezoneId") or "UTC"),
                    device_info=payload.get("device") if isinstance(payload.get("device"), dict) else {},
                    client_ip=client_ip,
                    initial_privacy=payload.get("initialPrivacy") if isinstance(payload.get("initialPrivacy"), dict) else None,
                )
                return int(HTTPStatus.OK), self._attach_login_metadata(res)

            if method == "POST" and path == "/v1/auth/google/nonce":
                if not self.auth_limiter.allow(f"nonce:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много запросов. Повторите через минуту."}
                return int(HTTPStatus.OK), self.auth.issue_google_nonce()

            if method == "POST" and path == "/v1/auth/google":
                if not self.auth_limiter.allow(f"google:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много попыток входа. Повторите через минуту."}
                res = self.auth.sign_in_with_google(
                    id_token=str(payload.get("idToken") or ""),
                    nonce=str(payload.get("nonce") or ""),
                    device_info=payload.get("device") if isinstance(payload.get("device"), dict) else {},
                    client_ip=client_ip,
                )
                return int(HTTPStatus.OK), self._attach_login_metadata(res)

            if method == "POST" and path == "/v1/auth/password/register":
                if not self.auth_limiter.allow(f"pwreg:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много попыток регистрации. Повторите через минуту."}
                res = self.auth.register_with_password(
                    login=str(payload.get("login") or payload.get("username") or ""),
                    password=str(payload.get("password") or ""),
                    display_name=str(payload.get("displayName") or ""),
                    device_info=payload.get("device") if isinstance(payload.get("device"), dict) else {},
                    client_ip=client_ip,
                )
                return int(HTTPStatus.OK), self._attach_login_metadata(res)

            if method == "POST" and path == "/v1/auth/password/login":
                if not self.auth_limiter.allow(f"pwlogin:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много попыток входа. Повторите через минуту."}
                res = self.auth.sign_in_with_password(
                    login=str(payload.get("login") or payload.get("username") or ""),
                    password=str(payload.get("password") or ""),
                    device_info=payload.get("device") if isinstance(payload.get("device"), dict) else {},
                    client_ip=client_ip,
                )
                return int(HTTPStatus.OK), self._attach_login_metadata(res)

            if method == "POST" and path == "/v1/auth/refresh":
                if not self.auth_limiter.allow(f"refresh:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много запросов обновления сессии."}
                res = self.auth.refresh_session(str(payload.get("refreshToken") or ""), client_ip=client_ip)
                uid = res["user"]["id"]
                sub = self.subscriptions.get_subscription_status(uid)
                res["entitlement"] = sub["entitlement"]
                res["developerKey"] = sub["developerKey"]
                res["quota"] = sub["quota"]
                res["subscription"] = sub["activeSubscription"]
                return int(HTTPStatus.OK), res

            if method == "POST" and path == "/v1/auth/logout":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    self.auth.logout_session(
                        user_id=principal["userId"],
                        session_id=principal["sessionId"],
                        all_devices=bool(payload.get("allDevices", False)),
                    )
                    return int(HTTPStatus.OK), {"ok": True}
                return None

            if method == "GET" and path == "/v1/auth/sessions":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), {
                    "sessions": self.auth.list_active_sessions(principal["userId"], principal["sessionId"]),
                }

            if method == "DELETE" and path.startswith("/v1/auth/sessions/"):
                principal = self.authenticate(headers)
                sid = urllib.parse.unquote(path[len("/v1/auth/sessions/"):].strip("/"))
                return int(HTTPStatus.OK), self.auth.revoke_session_by_id(principal["userId"], sid, client_ip=client_ip)

            if method == "POST" and path == "/v1/auth/password/change":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.auth.change_password(
                    user_id=principal["userId"],
                    current_password=str(payload.get("currentPassword") or ""),
                    new_password=str(payload.get("newPassword") or ""),
                    confirm_password=payload.get("confirmPassword"),
                    revoke_other_sessions=bool(payload.get("revokeOtherSessions", True)),
                    current_session_id=principal["sessionId"],
                    client_ip=client_ip,
                )

            if method == "POST" and path == "/v1/auth/password/reset/request":
                if not self.auth_limiter.allow(f"pwreset:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited", "message": "Слишком много запросов сброса пароля."}
                return int(HTTPStatus.OK), self.auth.request_password_reset(
                    username_or_email=str(payload.get("username") or payload.get("email") or payload.get("login") or ""),
                    client_ip=client_ip,
                )

            if method == "POST" and path == "/v1/auth/password/reset/confirm":
                if not self.auth_limiter.allow(f"pwresetc:{client_ip}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.auth.confirm_password_reset(
                    username_or_email=str(payload.get("username") or payload.get("email") or payload.get("login") or ""),
                    reset_code=str(payload.get("code") or ""),
                    new_password=str(payload.get("newPassword") or ""),
                    confirm_password=payload.get("confirmPassword"),
                    client_ip=client_ip,
                )

            # ================= ACCOUNT SERVICE =================
            if method == "GET" and path == "/v1/account/profile":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(principal["userId"]):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.accounts.get_account_profile(principal["userId"])

            if method in ("PATCH", "PUT") and path == "/v1/account/profile":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.auth.update_profile(principal["userId"], payload, client_ip=client_ip)

            if method == "POST" and path == "/v1/account/username":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.auth.change_username(
                    principal["userId"], str(payload.get("username") or ""), client_ip=client_ip,
                )

            if method == "POST" and path == "/v1/account/link-google":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.auth.link_google_account(
                    user_id=principal["userId"],
                    id_token=str(payload.get("idToken") or ""),
                    nonce=str(payload.get("nonce") or ""),
                    client_ip=client_ip,
                )

            if method == "GET" and path == "/v1/account/export":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(principal["userId"]):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.accounts.export_user_data(principal["userId"])

            if method == "DELETE" and path == "/v1/account":
                principal = self.authenticate(headers)
                self.audit.log("ACCOUNT_DELETED", user_id=principal["userId"], client_ip=client_ip)
                return int(HTTPStatus.OK), self.accounts.delete_account(principal["userId"])

            # ================= OPT-IN CLASS RATING (2.4.0-alpha) =================
            if method == "GET" and path == "/v1/class-rating":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(f"rating:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.class_rating.get_rating(
                    user_id=principal["userId"],
                    class_scope_hash=(qs.get("classScopeHash") or [""])[0],
                    subject_key=(qs.get("subjectKey") or ["all"])[0],
                    period_key=(qs.get("periodKey") or ["year"])[0],
                )

            if method == "PUT" and path == "/v1/class-rating/entry":
                principal = self.authenticate(headers)
                if not self.social_write_limiter.allow(f"rating_w:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.class_rating.upsert_entry(principal["userId"], payload)

            if method == "DELETE" and path == "/v1/class-rating/entry":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.class_rating.withdraw(principal["userId"])

            if method == "GET" and path == "/v1/class-rating/hidden":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(f"rating_h:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.class_rating.get_hidden_slots(
                    user_id=principal["userId"],
                    class_scope_hash=(qs.get("classScopeHash") or [""])[0],
                )

            if method == "PUT" and path == "/v1/class-rating/hide":
                principal = self.authenticate(headers)
                if not self.social_write_limiter.allow(f"rating_hw:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.class_rating.set_hidden(principal["userId"], payload)

            # ================= DEVELOPER KEY SUBSCRIPTION GRANTS (2.6.2-alpha) =================
            if method == "GET" and path == "/v1/developer/subscriptions/lookup":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(f"dev_lookup:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.developer.lookup_user_subscription(
                    dev_user_id=principal["userId"],
                    username=(qs.get("username") or [""])[0],
                    client_ip=client_ip,
                )

            if method == "POST" and path == "/v1/developer/subscriptions/grant":
                principal = self.authenticate(headers)
                if not self.social_write_limiter.allow(f"dev_grant:{principal['userId']}"):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                return int(HTTPStatus.OK), self.developer.grant_user_subscription(
                    dev_user_id=principal["userId"],
                    username=str(payload.get("username") or ""),
                    tier=str(payload.get("tier") or ""),
                    duration_days=payload.get("durationDays", 30),
                    client_ip=client_ip,
                )

            # ================= DEVELOPER EDITION 1.0 API (DEV ENV + SERVER-VERIFIED DEVELOPER ROLE ONLY) =================
            if path == "/v1/dev/status" and method == "GET":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.developer.dev_status(
                    principal["userId"], server_version=self.server_version, client_ip=client_ip,
                )

            if path == "/v1/dev/accounts":
                principal = self.authenticate(headers)
                if method == "GET":
                    return int(HTTPStatus.OK), {
                        "environment": self.developer.environment_name(),
                        "accounts": self.developer.list_test_accounts(principal["userId"], client_ip=client_ip),
                    }
                if method == "POST":
                    return int(HTTPStatus.CREATED), self.developer.create_test_account(
                        dev_user_id=principal["userId"],
                        username=str(payload.get("username") or ""),
                        display_name=str(payload.get("displayName") or ""),
                        tier=str(payload.get("tier") or "FREE"),
                        bio=str(payload.get("bio") or ""),
                        label=str(payload.get("label") or ""),
                        password=str(payload.get("password") or ""),
                        device_info=payload.get("device") if isinstance(payload.get("device"), dict) else None,
                        client_ip=client_ip,
                    )
                if method == "DELETE":
                    return int(HTTPStatus.OK), self.developer.purge_all_test_accounts(principal["userId"], client_ip=client_ip)

            if path.startswith("/v1/dev/accounts/"):
                principal = self.authenticate(headers)
                parts = path[len("/v1/dev/accounts/"):].strip("/").split("/")
                tid = urllib.parse.unquote(parts[0])
                if len(parts) == 2 and parts[1] == "session" and method == "POST":
                    return int(HTTPStatus.OK), self.developer.mint_test_session(
                        dev_user_id=principal["userId"],
                        target_user_id=tid,
                        device_info=payload.get("device") if isinstance(payload.get("device"), dict) else None,
                        client_ip=client_ip,
                    )
                if len(parts) == 1 and method in ("PATCH", "PUT"):
                    return int(HTTPStatus.OK), self.developer.update_test_account(
                        dev_user_id=principal["userId"],
                        target_user_id=tid,
                        updates=payload,
                        client_ip=client_ip,
                    )
                if len(parts) == 1 and method == "DELETE":
                    return int(HTTPStatus.OK), self.developer.delete_test_account(
                        dev_user_id=principal["userId"],
                        target_user_id=tid,
                        client_ip=client_ip,
                    )

            # ================= SYNCHRONIZATION SERVICE (1.8 preserved) =================
            if method == "GET" and path == "/v1/sync/state":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.sync.get_state(principal["userId"])

            if method == "POST" and path == "/v1/sync/push":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(principal["userId"]):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                device_id = str(payload.get("deviceId") or principal.get("deviceId") or "")[:128]
                changes = payload.get("changes")
                return int(HTTPStatus.OK), self.sync.push_changes(principal["userId"], device_id, changes)

            if method == "GET" and path == "/v1/sync/pull":
                principal = self.authenticate(headers)
                if not self.api_limiter.allow(principal["userId"]):
                    return int(HTTPStatus.TOO_MANY_REQUESTS), {"error": "rate_limited"}
                since_seq = int((qs.get("sinceSeq") or ["0"])[0])
                limit = int((qs.get("limit") or ["200"])[0])
                return int(HTTPStatus.OK), self.sync.pull_changes(principal["userId"], since_seq=since_seq, limit=limit)

            if method == "GET" and path == "/v1/sync/snapshot":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.sync.pull_full_snapshot(principal["userId"])

            # ================= SUBSCRIPTION & AI SERVICES (1.8 preserved) =================
            if method == "POST" and path.startswith("/v1/ai/ocr/"):
                principal = self.try_authenticate(headers)
                if principal is not None:
                    action = path.removeprefix("/v1/ai/ocr/")
                    user_id = principal["userId"]
                    request_id = str(payload.get("requestId", ""))
                    fingerprint = str(payload.get("kind", "homework-ocr"))
                    if fingerprint not in ("homework-ocr", "schedule-ocr", "grades-ocr", "local-chat"):
                        return int(HTTPStatus.BAD_REQUEST), {"error": "invalid_operation"}
                    lease = None
                    if action == "reserve":
                        lease = self.subscriptions.reserve_ai_operation(
                            user_id, request_id, fingerprint, replay_pending=True,
                        )
                    elif action in ("commit", "release"):
                        self.subscriptions.finish_ai_operation(
                            user_id, request_id, int(payload.get("lease") or 0), fingerprint,
                            success=action == "commit", model_id=fingerprint,
                        )
                    else:
                        return int(HTTPStatus.NOT_FOUND), {"error": "not_found"}
                    quota = self.subscriptions.get_subscription_status(user_id)["quota"]
                    return int(HTTPStatus.OK), {"lease": lease, "quota": quota}

            if method == "GET" and path == "/v1/subscriptions/status":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.subscriptions.get_subscription_status(principal["userId"])

            if method == "GET" and path == "/v1/auth/me":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    profile = self.accounts.get_account_profile(principal["userId"])
                    return int(HTTPStatus.OK), {
                        "user": profile["user"],
                        "developerKey": profile["developerKey"],
                        "entitlement": profile["entitlement"],
                        "quota": profile["quota"],
                    }
                return None

            if method == "GET" and path == "/v1/quota":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    return int(HTTPStatus.OK), self.subscriptions.get_subscription_status(principal["userId"])["quota"]
                return None

            if method == "GET" and path == "/v1/developer-keys/status":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    return int(HTTPStatus.OK), self.subscriptions.get_developer_key_status(principal["userId"])
                return None

            if method == "POST" and path == "/v1/developer-keys/activate":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    idem_key = str(headers.get("X-Idempotency-Key") or "").strip()
                    raw_key = str(payload.get("key") or payload.get("code") or "")
                    return self.subscriptions.activate_developer_key(
                        user_id=principal["userId"],
                        raw_key=raw_key,
                        idempotency_key=idem_key,
                        client_ip=client_ip,
                        device_id=str(principal.get("deviceId") or ""),
                    )
                return None

            if method == "POST" and path == "/v1/promos/redeem":
                principal = self.try_authenticate(headers)
                if principal is not None:
                    return self.subscriptions.redeem_promo(
                        user_id=principal["userId"],
                        raw_code=str(payload.get("code") or ""),
                    )
                return None

            if self.handle_admin_dev_keys and method == "POST" and path == "/v1/admin/developer-keys/generate":
                if not is_admin:
                    return int(HTTPStatus.FORBIDDEN), {"error": "admin_access_required"}
                bid, keys = self.subscriptions.generate_developer_keys(
                    count=int(payload.get("count", 20)),
                    label=str(payload.get("batchId") or ""),
                )
                return int(HTTPStatus.CREATED), {
                    "batchId": bid,
                    "count": len(keys),
                    "keys": [{"id": k["id"], "key": k["key"], "masked": k["masked"]} for k in keys],
                }

            if self.handle_admin_dev_keys and method == "POST" and path == "/v1/admin/developer-keys/revoke":
                if not is_admin:
                    return int(HTTPStatus.FORBIDDEN), {"error": "admin_access_required"}
                return int(HTTPStatus.OK), self.subscriptions.revoke_developer_key(
                    key_id=str(payload.get("keyId") or "").strip(),
                    user_id=str(payload.get("userId") or "").strip(),
                    reason=str(payload.get("reason") or "revoked_by_admin").strip(),
                )

            if self.handle_admin_dev_keys and method == "GET" and path == "/v1/admin/developer-keys/list":
                if not is_admin:
                    return int(HTTPStatus.FORBIDDEN), {"error": "admin_access_required"}
                return int(HTTPStatus.OK), {"keys": self.subscriptions.list_developer_keys()}

            if method == "POST" and path == "/v1/subscriptions/verify":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.subscriptions.verify_and_activate_purchase(
                    user_id=principal["userId"],
                    provider=str(payload.get("provider") or "google_play"),
                    purchase_token=str(payload.get("purchaseToken") or ""),
                    product_id=str(payload.get("productId") or ""),
                )

            if method == "POST" and path == "/v1/subscriptions/restore":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.subscriptions.get_subscription_status(principal["userId"])

            if method == "POST" and path == "/v1/subscriptions/cancel":
                principal = self.authenticate(headers)
                return int(HTTPStatus.OK), self.subscriptions.cancel_subscription(principal["userId"])

            if method == "POST" and path == "/v1/admin/subscriptions/refund":
                if not is_admin:
                    return int(HTTPStatus.FORBIDDEN), {"error": "admin_access_required"}
                return int(HTTPStatus.OK), self.subscriptions.process_refund(
                    external_payment_id=str(payload.get("externalPaymentId") or ""),
                    reason=str(payload.get("reason") or "refunded"),
                )

            # ================= CLOUD AI CHATS REST API (strictly separate from social chats!) =================
            if method == "GET" and path == "/v1/ai/chats":
                principal = self.authenticate(headers)
                with self.db.read() as conn:
                    rows = conn.fetchall(
                        "SELECT client_id, profile_id, title, pinned, archived, last_message_at, version, updated_at FROM chats WHERE user_id = ? AND deleted_at IS NULL ORDER BY last_message_at DESC",
                        (principal["userId"],),
                    )
                    latest_seq_row = conn.fetchone(
                        "SELECT COALESCE(MAX(seq), 0) AS s FROM sync_changes WHERE user_id = ?",
                        (principal["userId"],),
                    )
                chats = [
                    {
                        "clientId": r["client_id"],
                        "profileId": r["profile_id"],
                        "title": r["title"],
                        "pinned": bool(r["pinned"]),
                        "archived": bool(r["archived"]),
                        "lastMessageAt": int(r["last_message_at"] or 0),
                        "version": int(r["version"] or 1),
                        "updatedAt": int(r["updated_at"] or 0),
                    }
                    for r in rows
                ]
                return int(HTTPStatus.OK), {"chats": chats, "latestSeq": int(latest_seq_row["s"] if latest_seq_row else 0)}

            if method == "POST" and path == "/v1/ai/chats":
                principal = self.authenticate(headers)
                cid = str(payload.get("clientId") or payload.get("id") or "")
                res = self.sync.push_changes(
                    principal["userId"],
                    principal.get("deviceId") or "",
                    [{"entityType": "chat", "entityClientId": cid, "operation": "UPSERT", "payload": payload}],
                )
                return int(HTTPStatus.OK), res

            if path.startswith("/v1/ai/chats/"):
                rest = path[len("/v1/ai/chats/"):].strip("/")
                parts = rest.split("/")
                chat_id = urllib.parse.unquote(parts[0])
                if len(parts) == 1 and method == "DELETE":
                    principal = self.authenticate(headers)
                    res = self.sync.push_changes(
                        principal["userId"],
                        principal.get("deviceId") or "",
                        [{"entityType": "chat", "entityClientId": chat_id, "operation": "DELETE", "forceOverwrite": True}],
                    )
                    return int(HTTPStatus.OK), res
                if len(parts) == 2 and parts[1] == "messages":
                    principal = self.authenticate(headers)
                    if method == "GET":
                        with self.db.read() as conn:
                            owner = conn.fetchone(
                                "SELECT client_id FROM chats WHERE user_id = ? AND client_id = ? AND deleted_at IS NULL",
                                (principal["userId"], chat_id),
                            )
                            if not owner:
                                return int(HTTPStatus.NOT_FOUND), {"error": "chat_not_found"}
                            rows = conn.fetchall(
                                "SELECT * FROM messages WHERE user_id = ? AND chat_client_id = ? AND deleted_at IS NULL ORDER BY created_at ASC",
                                (principal["userId"], chat_id),
                            )
                        return int(HTTPStatus.OK), {
                            "chatId": chat_id,
                            "messages": [self.sync._row_to_payload("message", r) for r in rows],
                        }
                    if method == "POST":
                        msg_payload = dict(payload)
                        msg_payload["sessionId"] = chat_id
                        mid = str(msg_payload.get("clientId") or msg_payload.get("id") or "")
                        res = self.sync.push_changes(
                            principal["userId"],
                            principal.get("deviceId") or "",
                            [{"entityType": "message", "entityClientId": mid, "operation": "UPSERT", "payload": msg_payload}],
                        )
                        return int(HTTPStatus.OK), res

            return None
        except AuthError as err:
            return err.status_code, {"error": err.code, "message": str(err)}
        except SyncError as err:
            return err.status_code, {"error": err.code, "message": str(err)}
        except ClassRatingError as err:
            return err.status_code, {"error": err.code, "message": str(err)}
        except DevServiceError as err:
            return err.status_code, {"error": err.code, "message": str(err)}
        except PaymentProviderError as err:
            result = {"error": err.code, "message": str(err)}
            if err.status_code == 429:
                principal = self.try_authenticate(headers)
                if principal:
                    result["quota"] = self.subscriptions.get_subscription_status(principal["userId"])["quota"]
            return err.status_code, result
        except ValueError as err:
            return int(HTTPStatus.BAD_REQUEST), {"error": "bad_request", "message": str(err)}
