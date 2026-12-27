"""
Authentication Service for School Flow 1.8.

- Google Account Sign-In ONLY (Android Credential Manager -> Google ID Token -> RS256 JWKS verification).
- Identifies accounts strictly by Google Subject ID (`sub`), NEVER by email address.
- Issues one-time cryptographic nonces (`auth_nonces`) to prevent replay attacks.
- Issues short-lived signed access tokens (15 min) + rotating opaque refresh tokens (30 days).
- Detects refresh-token reuse and immediately revokes the compromised session family.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import time
import uuid
from typing import Any

from .db import DatabaseService, DbConnection
from .google_auth import GoogleIdTokenVerifier, GoogleTokenVerificationError, VerifiedGoogleIdentity
from .security_utils import (
    AuditLogger,
    ValidationError,
    hash_password,
    normalize_and_validate_username,
    validate_password_strength,
    validate_recovery_email,
    verify_password,
)

ACCESS_TOKEN_TTL_SEC = 15 * 60           # 15 minutes
REFRESH_TOKEN_TTL_SEC = 30 * 24 * 3600   # 30 days
NONCE_TTL_SEC = 5 * 60                   # 5 minutes
USERNAME_CHANGE_COOLDOWN_MS = 7 * 24 * 3600 * 1000  # 7 days
MAX_FAILED_LOGINS = 5
LOGIN_LOCKOUT_MS = 15 * 60 * 1000        # 15 minutes
RESET_TOKEN_TTL_MS = 15 * 60 * 1000      # 15 minutes


class AuthError(ValueError):
    def __init__(self, message: str, status_code: int = 401, code: str = "auth_error") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code


def _hash_secret(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64url_decode(raw: str) -> bytes:
    pad = "=" * (-len(raw) % 4)
    return base64.urlsafe_b64decode(raw + pad)


class AuthService:
    def __init__(
        self,
        db: DatabaseService,
        token_secret: str,
        google_verifier: GoogleIdTokenVerifier,
        clock: Any = time.time,
        audit: AuditLogger | None = None,
    ) -> None:
        self.db = db
        self._secret = token_secret.encode("utf-8")
        self.google_verifier = google_verifier
        self._clock = clock
        self.audit = audit or AuditLogger(db, clock=clock)

    def _now_ms(self) -> int:
        return int(self._clock() * 1000)

    def _now_sec(self) -> int:
        return int(self._clock())

    def issue_google_nonce(self) -> dict[str, Any]:
        now_ms = self._now_ms()
        expires_ms = now_ms + NONCE_TTL_SEC * 1000
        nonce = secrets.token_urlsafe(32)
        with self.db.transaction() as conn:
            # Clean up old expired nonces opportunistically
            conn.execute("DELETE FROM auth_nonces WHERE expires_at < ?", (now_ms - 3600_000,))
            conn.execute(
                "INSERT INTO auth_nonces(nonce, issued_at, expires_at, consumed_at) VALUES (?, ?, ?, NULL)",
                (nonce, now_ms, expires_ms),
            )
        return {
            "nonce": nonce,
            "expiresAtEpochMs": expires_ms,
            "googleSignInConfigured": self.google_verifier.is_configured(),
        }

    def _sign_access_token(self, user_id: str, session_id: str, google_sub: str) -> tuple[str, int]:
        now_sec = self._now_sec()
        exp_sec = now_sec + ACCESS_TOKEN_TTL_SEC
        header = _b64url(json.dumps({"alg": "HS256", "typ": "SFAT"}, separators=(",", ":")).encode("utf-8"))
        payload = _b64url(
            json.dumps(
                {
                    "uid": user_id,
                    "sid": session_id,
                    "sub": google_sub,
                    "iat": now_sec,
                    "exp": exp_sec,
                },
                separators=(",", ":"),
            ).encode("utf-8")
        )
        sig = hmac.new(self._secret, f"{header}.{payload}".encode("ascii"), hashlib.sha256).digest()
        return f"{header}.{payload}.{_b64url(sig)}", exp_sec * 1000

    def verify_access_token(self, token: str) -> dict[str, Any]:
        raw = (token or "").strip()
        parts = raw.split(".")
        if len(parts) != 3:
            raise AuthError("Недействительный токен доступа.", 401, "invalid_token")
        try:
            expected_sig = hmac.new(
                self._secret, f"{parts[0]}.{parts[1]}".encode("ascii"), hashlib.sha256
            ).digest()
            got_sig = _b64url_decode(parts[2])
            if not hmac.compare_digest(expected_sig, got_sig):
                raise AuthError("Неверная подпись токена доступа.", 401, "invalid_signature")
            claims = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
        except AuthError:
            raise
        except Exception as exc:
            raise AuthError("Некорректный формат токена доступа.", 401, "malformed_token") from exc

        now_sec = self._now_sec()
        if int(claims.get("exp") or 0) <= now_sec:
            raise AuthError("Срок действия токена доступа истёк.", 401, "token_expired")

        uid = str(claims.get("uid") or "").strip()
        sid = str(claims.get("sid") or "").strip()
        if not uid or not sid:
            raise AuthError("Неполные данные сессии.", 401, "invalid_claims")

        with self.db.read() as conn:
            sess = conn.fetchone(
                """
                SELECT s.id, s.user_id, s.device_id, s.family_id, s.revoked_at, s.expires_at,
                       u.display_name, u.email, u.avatar_url, u.tier, u.license_category
                FROM sessions s
                JOIN users u ON u.id = s.user_id
                WHERE s.id = ? AND s.user_id = ?
                """,
                (sid, uid),
            )
        if not sess:
            raise AuthError("Сессия не найдена или аккаунт удалён.", 401, "session_missing")
        if sess["revoked_at"] is not None:
            raise AuthError("Сессия была отозвана.", 401, "session_revoked")
        if int(sess["expires_at"]) <= self._now_ms():
            raise AuthError("Срок действия сессии истёк.", 401, "session_expired")

        return {
            "userId": sess["user_id"],
            "sessionId": sess["id"],
            "sessionFamilyId": sess["family_id"] or sess["id"],
            "deviceId": sess["device_id"] or "",
            "googleSub": str(claims.get("sub") or ""),
            "displayName": sess["display_name"],
            "email": sess["email"],
            "avatarUrl": sess["avatar_url"],
            "tier": sess["tier"],
            "licenseCategory": sess["license_category"],
        }

    def sign_in_with_google(
        self,
        id_token: str,
        nonce: str,
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        clean_nonce = (nonce or "").strip()
        if not clean_nonce or len(clean_nonce) < 16:
            raise AuthError("Отсутствует или некорректен одноразовый nonce.", 400, "invalid_nonce")

        # 1. Verify Google ID token cryptographically (RS256 JWKS, iss, aud, exp, iat, sub, nonce)
        try:
            identity: VerifiedGoogleIdentity = self.google_verifier.verify(id_token, expected_nonce=clean_nonce)
        except GoogleTokenVerificationError as exc:
            raise AuthError(str(exc), 401, "google_token_invalid") from exc

        now_ms = self._now_ms()
        dev = device_info or {}
        device_id = str(dev.get("deviceId") or "").strip()[:128] or str(uuid.uuid4())
        device_name = str(dev.get("deviceName") or "Android").strip()[:120]
        platform = str(dev.get("platform") or "android").strip()[:32]
        os_version = str(dev.get("osVersion") or "").strip()[:48]
        app_version = str(dev.get("appVersion") or "1.8.0").strip()[:48]
        ip_hash = _hash_secret(client_ip)[:32] if client_ip else ""

        with self.db.transaction() as conn:
            # 2. Atomically consume one-time nonce (replay protection!)
            nonce_row = conn.fetchone(
                "SELECT nonce, expires_at, consumed_at FROM auth_nonces WHERE nonce = ?",
                (clean_nonce,),
            )
            if not nonce_row:
                raise AuthError("Nonce не найден. Повторите попытку входа.", 401, "nonce_unknown")
            if nonce_row["consumed_at"] is not None:
                raise AuthError("Повторное использование запроса авторизации запрещено.", 401, "nonce_replayed")
            if int(nonce_row["expires_at"]) < now_ms:
                raise AuthError("Срок действия запроса авторизации истёк. Повторите вход.", 401, "nonce_expired")
            upd = conn.execute(
                "UPDATE auth_nonces SET consumed_at = ? WHERE nonce = ? AND consumed_at IS NULL",
                (now_ms, clean_nonce),
            )
            if upd.rowcount == 0:
                raise AuthError("Повторное использование запроса авторизации запрещено.", 401, "nonce_replayed")

            # 3. Lookup strictly by (provider='google', provider_sub=identity.sub) — NEVER by email!
            auth_row = conn.fetchone(
                "SELECT user_id FROM auth_identities WHERE provider = 'google' AND provider_sub = ?",
                (identity.sub,),
            )
            is_new_account = auth_row is None
            if is_new_account:
                user_id = str(uuid.uuid4())
                conn.execute(
                    """
                    INSERT INTO users(id, display_name, email, avatar_url, password_hash, tier, license_category, created_at, updated_at)
                    VALUES (?, ?, ?, ?, '', 'FREE', 'Free', ?, ?)
                    """,
                    (user_id, identity.name, identity.email, identity.picture, now_ms, now_ms),
                )
                conn.execute(
                    """
                    INSERT INTO auth_identities(id, user_id, provider, provider_sub, email, email_verified, created_at, updated_at)
                    VALUES (?, ?, 'google', ?, ?, ?, ?, ?)
                    """,
                    (str(uuid.uuid4()), user_id, identity.sub, identity.email, 1 if identity.email_verified else 0, now_ms, now_ms),
                )
                conn.execute(
                    """
                    INSERT INTO entitlements(
                        user_id, tier, license_category, daily_limit, unlimited_daily,
                        max_context_tokens, max_images, chat_history, experimental_profiles,
                        all_reasoning_levels, cloud_import, source, expires_at, updated_at
                    ) VALUES (?, 'FREE', 'Free', 25, 0, 24000, 2, 0, 0, 0, 1, 'free', NULL, ?)
                    """,
                    (user_id, now_ms),
                )
                conn.execute(
                    """
                    INSERT INTO user_profiles(user_id, created_at, updated_at)
                    VALUES (?, ?, ?)
                    """,
                    (user_id, now_ms, now_ms),
                )
                self._ensure_safe_privacy_defaults(conn, user_id, now_ms)
            else:
                user_id = str(auth_row["user_id"])
                conn.execute(
                    """
                    UPDATE users SET display_name = ?, email = ?, avatar_url = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    (identity.name, identity.email, identity.picture, now_ms, user_id),
                )
                conn.execute(
                    """
                    UPDATE auth_identities SET email = ?, email_verified = ?, updated_at = ?
                    WHERE provider = 'google' AND provider_sub = ?
                    """,
                    (identity.email, 1 if identity.email_verified else 0, now_ms, identity.sub),
                )

            # 4. Upsert registered device
            existing_dev = conn.fetchone("SELECT id, user_id FROM devices WHERE id = ?", (device_id,))
            if existing_dev and existing_dev["user_id"] == user_id:
                conn.execute(
                    """
                    UPDATE devices SET device_name = ?, platform = ?, os_version = ?, app_version = ?, last_seen_at = ?
                    WHERE id = ? AND user_id = ?
                    """,
                    (device_name, platform, os_version, app_version, now_ms, device_id, user_id),
                )
            else:
                if existing_dev and existing_dev["user_id"] != user_id:
                    device_id = str(uuid.uuid4())
                conn.execute(
                    """
                    INSERT INTO devices(id, user_id, device_name, platform, os_version, app_version, last_seen_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (device_id, user_id, device_name, platform, os_version, app_version, now_ms, now_ms),
                )

            # 5. Create session with rotating refresh token
            session_id = str(uuid.uuid4())
            family_id = str(uuid.uuid4())
            refresh_token = f"sfr_{secrets.token_urlsafe(48)}"
            refresh_hash = _hash_secret(refresh_token)
            refresh_exp_ms = now_ms + REFRESH_TOKEN_TTL_SEC * 1000
            conn.execute(
                """
                INSERT INTO sessions(id, user_id, device_id, refresh_token_hash, family_id, expires_at, revoked_at, created_at, last_used_at, ip_hash)
                VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                """,
                (session_id, user_id, device_id, refresh_hash, family_id, refresh_exp_ms, now_ms, now_ms, ip_hash),
            )

            user_dto = self._build_user_dto(conn, user_id)

        access_token, access_exp_ms = self._sign_access_token(user_id, session_id, identity.sub)
        return {
            "isNewAccount": is_new_account,
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": refresh_token,
            "refreshTokenExpiresAtMs": refresh_exp_ms,
            "sessionId": session_id,
            "sessionFamilyId": family_id,
            "deviceId": device_id,
            "user": user_dto,
        }

    def _hash_password_pbkdf2(self, password: str, salt_hex: str, iterations: int = 260000) -> str:
        dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), bytes.fromhex(salt_hex), iterations)
        return dk.hex()

    def _issue_session_for_user(
        self,
        conn: Any,
        user_id: str,
        subject_claim: str,
        device_info: dict[str, Any] | None,
        client_ip: str,
        now_ms: int,
    ) -> tuple[str, str, str, int, str, int]:
        dev = device_info or {}
        device_id = str(dev.get("deviceId") or "").strip()[:120] or str(uuid.uuid4())
        device_name = str(dev.get("deviceName") or "Android Device").strip()[:120]
        platform = str(dev.get("platform") or "android").strip()[:32]
        os_version = str(dev.get("osVersion") or "").strip()[:64]
        app_version = str(dev.get("appVersion") or "1.8.0").strip()[:32]
        ip_hash = _hash_secret(client_ip)[:32] if client_ip else ""

        existing_dev = conn.fetchone("SELECT id, user_id FROM devices WHERE id = ?", (device_id,))
        if existing_dev and existing_dev["user_id"] == user_id:
            conn.execute(
                """
                UPDATE devices SET device_name = ?, platform = ?, os_version = ?, app_version = ?, last_seen_at = ?
                WHERE id = ? AND user_id = ?
                """,
                (device_name, platform, os_version, app_version, now_ms, device_id, user_id),
            )
        else:
            if existing_dev and existing_dev["user_id"] != user_id:
                device_id = str(uuid.uuid4())
            conn.execute(
                """
                INSERT INTO devices(id, user_id, device_name, platform, os_version, app_version, last_seen_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (device_id, user_id, device_name, platform, os_version, app_version, now_ms, now_ms),
            )

        session_id = str(uuid.uuid4())
        family_id = str(uuid.uuid4())
        refresh_token = f"sfr_{secrets.token_urlsafe(48)}"
        refresh_hash = _hash_secret(refresh_token)
        refresh_exp_ms = now_ms + REFRESH_TOKEN_TTL_SEC * 1000
        conn.execute(
            """
            INSERT INTO sessions(id, user_id, device_id, refresh_token_hash, family_id, expires_at, revoked_at, created_at, last_used_at, ip_hash)
            VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
            """,
            (session_id, user_id, device_id, refresh_hash, family_id, refresh_exp_ms, now_ms, now_ms, ip_hash),
        )
        access_token, access_exp_ms = self._sign_access_token(user_id, session_id, subject_claim)
        return session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms

    def _ensure_safe_privacy_defaults(
        self,
        conn: Any,
        user_id: str,
        now_ms: int,
        initial_privacy: dict[str, Any] | None = None,
    ) -> None:
        """
        Creates initial privacy settings for a brand-new account ONLY.
        NEVER overwrites existing privacy settings of previously registered accounts.
        Strangers NEVER receive access to schedule, homework, or exact online activity.
        """
        exists = conn.fetchone("SELECT user_id FROM privacy_settings WHERE user_id = ?", (user_id,))
        if not exists:
            opts = initial_privacy if isinstance(initial_privacy, dict) else {}
            share_schedule = bool(opts.get("shareScheduleWithFriends", False))
            show_activity = bool(opts.get("showActivityStatus", True)) if "showActivityStatus" in opts else True
            sched_vis = "ALL_FRIENDS" if share_schedule else "NOBODY"
            online_vis = "ALL_FRIENDS" if show_activity else "NOBODY"
            conn.execute(
                """
                INSERT INTO privacy_settings(
                    user_id, avatar_vis, display_name_vis,
                    study_status_vis, current_subject_vis, lesson_end_time_vis, break_end_time_vis,
                    day_schedule_vis, week_schedule_vis, homework_vis, homework_status_vis,
                    online_status_vis, typing_indicator_vis, read_receipts_vis, updated_at
                ) VALUES (?, 'ALL_FRIENDS', 'ALL_FRIENDS',
                          ?, ?, ?, ?,
                          ?, ?, 'NOBODY', 'NOBODY',
                          ?, 'ALL_FRIENDS', 'ALL_FRIENDS', ?)
                """,
                (
                    user_id,
                    sched_vis, sched_vis, sched_vis, sched_vis,
                    sched_vis, sched_vis,
                    online_vis,
                    now_ms,
                ),
            )

    def _build_user_dto(self, conn: Any, user_id: str, fallback_login: str = "") -> dict[str, Any]:
        u = conn.fetchone("SELECT * FROM users WHERE id = ?", (user_id,))
        prof = conn.fetchone("SELECT * FROM user_profiles WHERE user_id = ?", (user_id,))
        g_row = conn.fetchone("SELECT provider_sub FROM auth_identities WHERE user_id = ? AND provider = 'google'", (user_id,))
        has_pw = (
            conn.fetchone("SELECT 1 AS ok FROM user_credentials WHERE user_id = ?", (user_id,)) is not None
            or conn.fetchone("SELECT 1 AS ok FROM password_credentials WHERE user_id = ?", (user_id,)) is not None
        )
        linked = []
        if has_pw:
            linked.append("skullflow_password")
        if g_row:
            linked.append("google")
        return {
            "id": user_id,
            "username": (prof["username"] or "") if prof else "",
            "googleSub": (g_row["provider_sub"] or "") if g_row else "",
            "displayName": (u["display_name"] or "") if u else "",
            "bio": (prof["bio"] or "") if prof else "",
            "email": ((u["email"] or "") if u else "") or fallback_login,
            "recoveryEmail": (prof["recovery_email"] or "") if prof else "",
            "recoveryEmailVerified": bool(prof["recovery_email_verified"]) if prof else False,
            "avatarUrl": (u["avatar_url"] or "") if u else "",
            "avatarMediaId": (prof["avatar_media_id"] or "") if prof else "",
            "timezoneId": (prof["timezone_id"] or "UTC") if prof else "UTC",
            "searchableByUsername": bool(prof["searchable_by_username"]) if prof else True,
            "allowFriendRequests": bool(prof["allow_friend_requests"]) if prof else True,
            "linkedProviders": linked,
            "tier": (u["tier"] or "FREE") if u else "FREE",
            "licenseCategory": (u["license_category"] or "Free") if u else "Free",
        }

    def check_username_availability(self, raw_username: str) -> dict[str, Any]:
        try:
            clean = normalize_and_validate_username(raw_username)
        except ValidationError as exc:
            return {"available": False, "username": "", "code": exc.code, "message": str(exc)}
        with self.db.read() as conn:
            taken = conn.fetchone("SELECT 1 AS ok FROM user_profiles WHERE username = ?", (clean,))
            if not taken:
                taken = conn.fetchone("SELECT 1 AS ok FROM password_credentials WHERE login_key = ?", (clean,))
        if taken:
            return {"available": False, "username": clean, "code": "username_taken", "message": f"Логин @{clean} уже занят."}
        return {"available": True, "username": clean, "code": "ok", "message": f"Логин @{clean} свободен."}

    def register_skullflow_account(
        self,
        username: str,
        password: str,
        password_confirm: str | None = None,
        display_name: str = "",
        bio: str = "",
        recovery_email: str = "",
        timezone_id: str = "UTC",
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
        initial_privacy: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """
        Skull Flow Account 1.0 registration:
        - Strict @username validation (case-insensitive, ASCII, reserved & homoglyph protection).
        - Immutable UUID `user_id` primary key.
        - Argon2id / scrypt memory-hard password hashing with per-user random salt.
        - Safe privacy defaults (all academic sharing = NOBODY).
        """
        try:
            clean_username = normalize_and_validate_username(username)
            validate_password_strength(password, password_confirm)
            clean_email = validate_recovery_email(recovery_email)
        except ValidationError as exc:
            raise AuthError(str(exc), exc.status_code, exc.code) from exc

        clean_name = (display_name or "").strip()[:80]
        if len(clean_name) < 1:
            raise AuthError("Укажите отображаемое имя.", 400, "invalid_display_name")
        clean_bio = (bio or "").strip()[:240]
        clean_tz = (timezone_id or "UTC").strip()[:64] or "UTC"

        now_ms = self._now_ms()
        algo, params, salt_hex, pw_hash = hash_password(password)

        with self.db.transaction() as conn:
            taken = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ?", (clean_username,))
            if not taken:
                taken = conn.fetchone("SELECT user_id FROM password_credentials WHERE login_key = ?", (clean_username,))
            if taken:
                raise AuthError(f"Логин @{clean_username} уже занят. Выберите другой.", 409, "username_taken")

            user_id = str(uuid.uuid4())
            conn.execute(
                """
                INSERT INTO users(id, display_name, email, avatar_url, password_hash, tier, license_category, created_at, updated_at)
                VALUES (?, ?, ?, '', '', 'FREE', 'Free', ?, ?)
                """,
                (user_id, clean_name, clean_email, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                """,
                (user_id, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_profiles(
                    user_id, username, bio, recovery_email, recovery_email_verified,
                    timezone_id, searchable_by_username, allow_friend_requests,
                    last_active_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, 1, 1, ?, ?, ?)
                """,
                (user_id, clean_username, clean_bio, clean_email, 0, clean_tz, now_ms, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO entitlements(
                    user_id, tier, license_category, daily_limit, unlimited_daily,
                    max_context_tokens, max_images, chat_history, experimental_profiles,
                    all_reasoning_levels, cloud_import, source, expires_at, updated_at
                ) VALUES (?, 'FREE', 'Free', 25, 0, 24000, 2, 0, 0, 0, 1, 'free', NULL, ?)
                """,
                (user_id, now_ms),
            )
            self._ensure_safe_privacy_defaults(conn, user_id, now_ms, initial_privacy=initial_privacy)
            session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms = (
                self._issue_session_for_user(conn, user_id, f"sf:{user_id}", device_info, client_ip, now_ms)
            )
            family_row = conn.fetchone("SELECT family_id FROM sessions WHERE id = ?", (session_id,))
            family_id = str(family_row["family_id"]) if family_row else session_id
            user_dto = self._build_user_dto(conn, user_id)

        self.audit.log("ACCOUNT_REGISTERED", user_id=user_id, client_ip=client_ip, meta={"algo": algo})
        return {
            "isNewAccount": True,
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": refresh_token,
            "refreshTokenExpiresAtMs": refresh_exp_ms,
            "sessionId": session_id,
            "sessionFamilyId": family_id,
            "deviceId": device_id,
            "user": user_dto,
        }

    def register_with_password(
        self,
        login: str,
        password: str,
        display_name: str = "",
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        """Legacy v1.8 registration endpoint preserved for backward compatibility; uses strong KDF + profile creation."""
        clean_login = (login or "").strip().lower().lstrip("@")
        if len(clean_login) < 3 or len(clean_login) > 120:
            raise AuthError("Укажите логин от 3 до 120 символов.", 400, "invalid_login")
        try:
            validate_password_strength(password)
        except ValidationError as exc:
            raise AuthError(str(exc), exc.status_code, "invalid_password") from exc

        now_ms = self._now_ms()
        algo, params, salt_hex, pw_hash = hash_password(password)
        name = (display_name or "").strip()[:100] or clean_login.split("@")[0]
        email_val = clean_login if "@" in clean_login else ""
        # Also assign clean @username if the login is a valid username handle
        valid_username: str | None = None
        try:
            valid_username = normalize_and_validate_username(clean_login)
        except ValidationError:
            valid_username = None

        with self.db.transaction() as conn:
            exists = conn.fetchone("SELECT user_id FROM password_credentials WHERE login_key = ?", (clean_login,))
            if not exists and valid_username:
                exists = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ?", (valid_username,))
            if exists:
                raise AuthError("Аккаунт с таким логином уже существует. Выполните вход.", 409, "login_taken")
            user_id = str(uuid.uuid4())
            conn.execute(
                """
                INSERT INTO users(id, display_name, email, avatar_url, password_hash, tier, license_category, created_at, updated_at)
                VALUES (?, ?, ?, '', '', 'FREE', 'Free', ?, ?)
                """,
                (user_id, name, email_val, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO password_credentials(user_id, login_key, password_salt, password_hash, iterations, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (user_id, clean_login, salt_hex, pw_hash, 0, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                """,
                (user_id, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO user_profiles(
                    user_id, username, recovery_email, recovery_email_verified,
                    last_active_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (user_id, valid_username, email_val, 0, now_ms, now_ms, now_ms),
            )
            conn.execute(
                """
                INSERT INTO entitlements(
                    user_id, tier, license_category, daily_limit, unlimited_daily,
                    max_context_tokens, max_images, chat_history, experimental_profiles,
                    all_reasoning_levels, cloud_import, source, expires_at, updated_at
                ) VALUES (?, 'FREE', 'Free', 25, 0, 24000, 2, 0, 0, 0, 1, 'free', NULL, ?)
                """,
                (user_id, now_ms),
            )
            self._ensure_safe_privacy_defaults(conn, user_id, now_ms)
            session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms = (
                self._issue_session_for_user(conn, user_id, f"pw:{user_id}", device_info, client_ip, now_ms)
            )
            family_row = conn.fetchone("SELECT family_id FROM sessions WHERE id = ?", (session_id,))
            family_id = str(family_row["family_id"]) if family_row else session_id
            user_dto = self._build_user_dto(conn, user_id, fallback_login=clean_login)

        self.audit.log("ACCOUNT_REGISTERED", user_id=user_id, client_ip=client_ip, meta={"algo": algo})
        return {
            "isNewAccount": True,
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": refresh_token,
            "refreshTokenExpiresAtMs": refresh_exp_ms,
            "sessionId": session_id,
            "sessionFamilyId": family_id,
            "deviceId": device_id,
            "user": user_dto,
        }

    def sign_in_with_password(
        self,
        login: str,
        password: str,
        device_info: dict[str, Any] | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        clean_login = (login or "").strip().lower().lstrip("@")
        if not clean_login or not password:
            raise AuthError("Введите логин и пароль Skull Flow.", 400, "missing_credentials")
        now_ms = self._now_ms()
        locked = False
        failed_uid: str | None = None

        with self.db.read() as conn:
            prof = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ?", (clean_login,))
            legacy_cred = conn.fetchone("SELECT user_id FROM password_credentials WHERE login_key = ?", (clean_login,))
            lookup_uid = prof["user_id"] if prof else (legacy_cred["user_id"] if legacy_cred else None)
        if not lookup_uid:
            self.audit.log("LOGIN_FAILED", client_ip=client_ip, outcome="INVALID_USER")
            raise AuthError("Неверный логин или пароль Skull Flow.", 401, "invalid_credentials")

        with self.db.transaction() as conn:
            # Resolve user by user_profiles.username OR legacy password_credentials.login_key
            prof = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ?", (clean_login,))
            legacy_cred = conn.fetchone("SELECT * FROM password_credentials WHERE login_key = ?", (clean_login,))
            user_id = prof["user_id"] if prof else (legacy_cred["user_id"] if legacy_cred else None)
            if not user_id:
                raise AuthError("Неверный логин или пароль Skull Flow.", 401, "invalid_credentials")

            modern_cred = conn.fetchone("SELECT * FROM user_credentials WHERE user_id = ?", (user_id,))
            if modern_cred and int(modern_cred["locked_until"] or 0) > now_ms:
                locked = True
            else:
                verified = False
                needs_upgrade = False
                if modern_cred:
                    verified = verify_password(
                        password,
                        modern_cred["algo"],
                        modern_cred["params_json"],
                        modern_cred["salt_hex"],
                        modern_cred["password_hash"],
                    )
                elif legacy_cred:
                    verified = verify_password(
                        password,
                        "pbkdf2_sha256",
                        json.dumps({"iterations": int(legacy_cred["iterations"] or 260000)}),
                        legacy_cred["password_salt"],
                        legacy_cred["password_hash"],
                    )
                    needs_upgrade = verified

                if not verified:
                    failed_uid = user_id
                    if modern_cred:
                        attempts = int(modern_cred["failed_attempts"] or 0) + 1
                        lock_until = (now_ms + LOGIN_LOCKOUT_MS) if attempts >= MAX_FAILED_LOGINS else 0
                        conn.execute(
                            "UPDATE user_credentials SET failed_attempts = ?, locked_until = ?, updated_at = ? WHERE user_id = ?",
                            (attempts, lock_until, now_ms, user_id),
                        )
                else:
                    if needs_upgrade:
                        algo, params, salt_hex, pw_hash = hash_password(password)
                        conn.execute(
                            """
                            INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                            """,
                            (user_id, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
                        )
                    elif modern_cred and (int(modern_cred["failed_attempts"] or 0) > 0 or int(modern_cred["locked_until"] or 0) > 0):
                        conn.execute(
                            "UPDATE user_credentials SET failed_attempts = 0, locked_until = 0, updated_at = ? WHERE user_id = ?",
                            (now_ms, user_id),
                        )
                    conn.execute("UPDATE user_profiles SET last_active_at = ? WHERE user_id = ?", (now_ms, user_id))
                    self._ensure_safe_privacy_defaults(conn, user_id, now_ms)
                    session_id, device_id, access_token, access_exp_ms, refresh_token, refresh_exp_ms = (
                        self._issue_session_for_user(conn, user_id, f"sf:{user_id}", device_info, client_ip, now_ms)
                    )
                    family_row = conn.fetchone("SELECT family_id FROM sessions WHERE id = ?", (session_id,))
                    family_id = str(family_row["family_id"]) if family_row else session_id
                    user_dto = self._build_user_dto(conn, user_id, fallback_login=clean_login)

        if locked:
            self.audit.log("LOGIN_LOCKED", user_id=user_id, client_ip=client_ip, outcome="LOCKED")
            raise AuthError("Слишком много неудачных попыток входа. Попробуйте через 15 минут.", 429, "account_locked")
        if failed_uid is not None:
            self.audit.log("LOGIN_FAILED", user_id=failed_uid, client_ip=client_ip, outcome="BAD_PASSWORD")
            raise AuthError("Неверный логин или пароль Skull Flow.", 401, "invalid_credentials")

        self.audit.log("LOGIN_SUCCESS", user_id=user_id, client_ip=client_ip)
        return {
            "isNewAccount": False,
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": refresh_token,
            "refreshTokenExpiresAtMs": refresh_exp_ms,
            "sessionId": session_id,
            "sessionFamilyId": family_id,
            "deviceId": device_id,
            "user": user_dto,
        }

    def list_active_sessions(self, user_id: str, current_session_id: str) -> list[dict[str, Any]]:
        now_ms = self._now_ms()
        with self.db.read() as conn:
            rows = conn.fetchall(
                """
                SELECT s.id, s.device_id, s.created_at, s.last_used_at, s.expires_at,
                       d.device_name, d.platform, d.os_version, d.app_version
                FROM sessions s
                LEFT JOIN devices d ON d.id = s.device_id
                WHERE s.user_id = ? AND s.revoked_at IS NULL AND s.expires_at > ?
                ORDER BY s.last_used_at DESC
                """,
                (user_id, now_ms),
            )
        return [
            {
                "sessionId": r["id"],
                "deviceId": r["device_id"] or "",
                "deviceName": r["device_name"] or "Устройство Skull Flow",
                "platform": r["platform"] or "android",
                "osVersion": r["os_version"] or "",
                "appVersion": r["app_version"] or "",
                "current": r["id"] == current_session_id,
                "createdAtEpochMs": int(r["created_at"]),
                "lastUsedAtEpochMs": int(r["last_used_at"]),
                "expiresAtEpochMs": int(r["expires_at"]),
            }
            for r in rows
        ]

    def revoke_session_by_id(self, user_id: str, target_session_id: str, client_ip: str = "") -> dict[str, Any]:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            res = conn.execute(
                "UPDATE sessions SET revoked_at = ? WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
                (now_ms, target_session_id, user_id),
            )
            if res.rowcount == 0:
                raise AuthError("Сессия не найдена или уже завершена.", 404, "session_not_found")
        self.audit.log("SESSION_REVOKED", user_id=user_id, client_ip=client_ip, meta={"sessionId": target_session_id})
        return {"ok": True, "revokedSessionId": target_session_id}

    def change_password(
        self,
        user_id: str,
        current_password: str,
        new_password: str,
        confirm_password: str | None = None,
        revoke_other_sessions: bool = True,
        current_session_id: str = "",
        client_ip: str = "",
    ) -> dict[str, Any]:
        try:
            validate_password_strength(new_password, confirm_password)
        except ValidationError as exc:
            raise AuthError(str(exc), exc.status_code, exc.code) from exc

        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            modern = conn.fetchone("SELECT * FROM user_credentials WHERE user_id = ?", (user_id,))
            legacy = conn.fetchone("SELECT * FROM password_credentials WHERE user_id = ?", (user_id,))
            if modern:
                if not verify_password(current_password, modern["algo"], modern["params_json"], modern["salt_hex"], modern["password_hash"]):
                    raise AuthError("Текущий пароль указан неверно.", 401, "invalid_current_password")
            elif legacy:
                ok = verify_password(
                    current_password,
                    "pbkdf2_sha256",
                    json.dumps({"iterations": int(legacy["iterations"] or 260000)}),
                    legacy["password_salt"],
                    legacy["password_hash"],
                )
                if not ok:
                    raise AuthError("Текущий пароль указан неверно.", 401, "invalid_current_password")
            # Note: Google-only users adding a password for the first time have neither row and may set one!

            algo, params, salt_hex, pw_hash = hash_password(new_password)
            if modern:
                conn.execute(
                    """
                    UPDATE user_credentials
                    SET algo = ?, params_json = ?, salt_hex = ?, password_hash = ?,
                        failed_attempts = 0, locked_until = 0, updated_at = ?
                    WHERE user_id = ?
                    """,
                    (algo, json.dumps(params), salt_hex, pw_hash, now_ms, user_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                    """,
                    (user_id, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
                )
            revoked_others = 0
            if revoke_other_sessions:
                res = conn.execute(
                    "UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND id != ? AND revoked_at IS NULL",
                    (now_ms, user_id, current_session_id),
                )
                revoked_others = res.rowcount
        self.audit.log("PASSWORD_CHANGED", user_id=user_id, client_ip=client_ip, meta={"revokedOthers": revoked_others})
        return {"ok": True, "revokedOtherSessions": revoked_others}

    def request_password_reset(self, username_or_email: str, client_ip: str = "", expose_code_for_test: bool = False) -> dict[str, Any]:
        """
        Generates a short-lived hashed password reset token if the account has a confirmed recovery email.
        Does NOT leak whether a username exists to unauthenticated callers; honestly reports whether
        an SMTP mail relay is configured on the server.
        """
        clean = (username_or_email or "").strip().lower().lstrip("@")
        if not clean:
            raise AuthError("Укажите логин или адрес почты восстановления.", 400, "missing_identifier")
        now_ms = self._now_ms()
        issued_code: str | None = None
        target_uid: str | None = None

        with self.db.transaction() as conn:
            prof = conn.fetchone(
                "SELECT user_id, recovery_email, recovery_email_verified FROM user_profiles WHERE username = ? OR recovery_email = ?",
                (clean, clean),
            )
            if prof and prof["recovery_email"] and bool(prof["recovery_email_verified"]):
                target_uid = prof["user_id"]
                issued_code = f"{secrets.randbelow(900000) + 100000}"
                code_hash = _hash_secret(f"{target_uid}:{issued_code}")
                conn.execute(
                    "UPDATE password_reset_tokens SET consumed_at = ? WHERE user_id = ? AND consumed_at IS NULL",
                    (now_ms, target_uid),
                )
                conn.execute(
                    """
                    INSERT INTO password_reset_tokens(id, user_id, code_hash, delivery_email, expires_at, consumed_at, created_at)
                    VALUES (?, ?, ?, ?, ?, NULL, ?)
                    """,
                    (str(uuid.uuid4()), target_uid, code_hash, prof["recovery_email"], now_ms + RESET_TOKEN_TTL_MS, now_ms),
                )

        if target_uid:
            self.audit.log("PASSWORD_RESET_REQUESTED", user_id=target_uid, client_ip=client_ip)
        import os as _os
        smtp_configured = bool(_os.environ.get("SMTP_HOST", "").strip())
        out: dict[str, Any] = {
            "ok": True,
            "emailDeliveryConfigured": smtp_configured,
            "message": (
                "Если к аккаунту привязана почта восстановления, код отправлен на неё."
                if smtp_configured
                else "Запрос сброса пароля зарегистрирован, но почтовая отправка (SMTP) на сервере ещё не настроена."
            ),
        }
        if expose_code_for_test and issued_code is not None:
            out["_testResetCode"] = issued_code
        return out

    def confirm_password_reset(
        self,
        username_or_email: str,
        reset_code: str,
        new_password: str,
        confirm_password: str | None = None,
        client_ip: str = "",
    ) -> dict[str, Any]:
        clean = (username_or_email or "").strip().lower().lstrip("@")
        code = (reset_code or "").strip()
        if not clean or not code:
            raise AuthError("Укажите логин и код восстановления.", 400, "invalid_reset_request")
        try:
            validate_password_strength(new_password, confirm_password)
        except ValidationError as exc:
            raise AuthError(str(exc), exc.status_code, exc.code) from exc

        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            prof = conn.fetchone(
                "SELECT user_id FROM user_profiles WHERE username = ? OR recovery_email = ?",
                (clean, clean),
            )
            if not prof:
                raise AuthError("Неверный или просроченный код восстановления.", 400, "invalid_reset_code")
            user_id = prof["user_id"]
            expected_hash = _hash_secret(f"{user_id}:{code}")
            tok = conn.fetchone(
                """
                SELECT id, expires_at, consumed_at FROM password_reset_tokens
                WHERE user_id = ? AND code_hash = ?
                ORDER BY created_at DESC LIMIT 1
                """,
                (user_id, expected_hash),
            )
            if not tok or tok["consumed_at"] is not None or int(tok["expires_at"]) < now_ms:
                raise AuthError("Неверный или просроченный код восстановления.", 400, "invalid_reset_code")

            conn.execute("UPDATE password_reset_tokens SET consumed_at = ? WHERE id = ?", (now_ms, tok["id"]))
            algo, params, salt_hex, pw_hash = hash_password(new_password)
            modern = conn.fetchone("SELECT user_id FROM user_credentials WHERE user_id = ?", (user_id,))
            if modern:
                conn.execute(
                    """
                    UPDATE user_credentials
                    SET algo = ?, params_json = ?, salt_hex = ?, password_hash = ?,
                        failed_attempts = 0, locked_until = 0, updated_at = ?
                    WHERE user_id = ?
                    """,
                    (algo, json.dumps(params), salt_hex, pw_hash, now_ms, user_id),
                )
            else:
                conn.execute(
                    """
                    INSERT INTO user_credentials(user_id, algo, params_json, salt_hex, password_hash, failed_attempts, locked_until, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)
                    """,
                    (user_id, algo, json.dumps(params), salt_hex, pw_hash, now_ms, now_ms),
                )
            # Revoke all existing sessions after password reset!
            conn.execute("UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", (now_ms, user_id))

        self.audit.log("PASSWORD_RESET_COMPLETED", user_id=user_id, client_ip=client_ip)
        return {"ok": True, "message": "Пароль обновлён. Войдите с новым паролем."}

    def link_google_account(
        self,
        user_id: str,
        id_token: str,
        nonce: str,
        client_ip: str = "",
    ) -> dict[str, Any]:
        """
        Explicitly links a Google Account to an already authenticated Skull Flow Account
        after cryptographic ID token + nonce verification.
        NEVER auto-merges two distinct accounts!
        """
        clean_nonce = (nonce or "").strip()
        if len(clean_nonce) < 16:
            raise AuthError("Отсутствует одноразовый nonce.", 400, "invalid_nonce")
        try:
            identity: VerifiedGoogleIdentity = self.google_verifier.verify(id_token, expected_nonce=clean_nonce)
        except GoogleTokenVerificationError as exc:
            raise AuthError(str(exc), 401, "google_token_invalid") from exc

        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            nonce_row = conn.fetchone("SELECT nonce, expires_at, consumed_at FROM auth_nonces WHERE nonce = ?", (clean_nonce,))
            if not nonce_row or nonce_row["consumed_at"] is not None or int(nonce_row["expires_at"]) < now_ms:
                raise AuthError("Недействительный или истёкший nonce.", 401, "nonce_invalid")
            upd_nonce = conn.execute(
                "UPDATE auth_nonces SET consumed_at = ? WHERE nonce = ? AND consumed_at IS NULL",
                (now_ms, clean_nonce),
            )
            if upd_nonce.rowcount != 1:
                raise AuthError("Недействительный или истёкший nonce.", 401, "nonce_invalid")

            bound = conn.fetchone(
                "SELECT user_id FROM auth_identities WHERE provider = 'google' AND provider_sub = ?",
                (identity.sub,),
            )
            if bound:
                if bound["user_id"] == user_id:
                    return {"ok": True, "alreadyLinked": True, "user": self._build_user_dto(conn, user_id)}
                raise AuthError(
                    "Этот аккаунт Google уже привязан к другому аккаунту Skull Flow. Автоматическое объединение отключено для безопасности.",
                    409,
                    "google_already_linked_elsewhere",
                )

            existing_for_user = conn.fetchone(
                "SELECT id FROM auth_identities WHERE user_id = ? AND provider = 'google'",
                (user_id,),
            )
            if existing_for_user:
                raise AuthError("К вашему аккаунту уже привязан другой аккаунт Google.", 409, "google_already_bound")

            conn.execute(
                """
                INSERT INTO auth_identities(id, user_id, provider, provider_sub, email, email_verified, created_at, updated_at)
                VALUES (?, ?, 'google', ?, ?, ?, ?, ?)
                """,
                (str(uuid.uuid4()), user_id, identity.sub, identity.email, 1 if identity.email_verified else 0, now_ms, now_ms),
            )
            user_dto = self._build_user_dto(conn, user_id)

        self.audit.log("GOOGLE_LINKED", user_id=user_id, client_ip=client_ip)
        return {"ok": True, "alreadyLinked": False, "user": user_dto}

    def update_profile(
        self,
        user_id: str,
        updates: dict[str, Any],
        client_ip: str = "",
    ) -> dict[str, Any]:
        if not isinstance(updates, dict):
            raise AuthError("Некорректные данные профиля.", 400)
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            u = conn.fetchone("SELECT * FROM users WHERE id = ?", (user_id,))
            if not u:
                raise AuthError("Аккаунт не найден.", 404)
            prof = conn.fetchone("SELECT * FROM user_profiles WHERE user_id = ?", (user_id,))
            if not prof:
                conn.execute("INSERT INTO user_profiles(user_id, created_at, updated_at) VALUES (?, ?, ?)", (user_id, now_ms, now_ms))
                prof = conn.fetchone("SELECT * FROM user_profiles WHERE user_id = ?", (user_id,))

            if "displayName" in updates:
                dn = str(updates["displayName"] or "").strip()[:80]
                if not dn:
                    raise AuthError("Отображаемое имя не может быть пустым.", 400, "invalid_display_name")
                conn.execute("UPDATE users SET display_name = ?, updated_at = ? WHERE id = ?", (dn, now_ms, user_id))

            p_sets: list[str] = []
            p_params: list[Any] = []
            if "bio" in updates:
                p_sets.append("bio = ?")
                p_params.append(str(updates["bio"] or "").strip()[:240])
            if "avatarMediaId" in updates:
                amid = str(updates["avatarMediaId"] or "").strip()
                if amid:
                    mf = conn.fetchone("SELECT owner_user_id FROM media_files WHERE id = ?", (amid,))
                    if not mf or mf["owner_user_id"] != user_id:
                        raise AuthError("Недопустимый файл аватара.", 403, "invalid_avatar")
                p_sets.append("avatar_media_id = ?")
                p_params.append(amid or None)
            if "recoveryEmail" in updates:
                try:
                    rem = validate_recovery_email(str(updates["recoveryEmail"] or ""))
                except ValidationError as exc:
                    raise AuthError(str(exc), exc.status_code, exc.code) from exc
                p_sets.append("recovery_email = ?")
                p_params.append(rem)
                p_sets.append("recovery_email_verified = ?")
                p_params.append(0)
            if "timezoneId" in updates:
                p_sets.append("timezone_id = ?")
                p_params.append((str(updates["timezoneId"] or "UTC").strip()[:64]) or "UTC")
            if "searchableByUsername" in updates:
                p_sets.append("searchable_by_username = ?")
                p_params.append(1 if bool(updates["searchableByUsername"]) else 0)
            if "allowFriendRequests" in updates:
                p_sets.append("allow_friend_requests = ?")
                p_params.append(1 if bool(updates["allowFriendRequests"]) else 0)

            if p_sets:
                p_sets.append("updated_at = ?")
                p_params.extend([now_ms, user_id])
                conn.execute(f"UPDATE user_profiles SET {', '.join(p_sets)} WHERE user_id = ?", p_params)

            user_dto = self._build_user_dto(conn, user_id)

        return {"ok": True, "user": user_dto}

    def change_username(self, user_id: str, new_username: str, client_ip: str = "") -> dict[str, Any]:
        """Changes mutable @username handle while keeping immutable UUID `user_id` (preserves all friends/chats/data)."""
        try:
            clean = normalize_and_validate_username(new_username)
        except ValidationError as exc:
            raise AuthError(str(exc), exc.status_code, exc.code) from exc
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            prof = conn.fetchone("SELECT username, username_changed_at FROM user_profiles WHERE user_id = ?", (user_id,))
            if not prof:
                conn.execute("INSERT INTO user_profiles(user_id, created_at, updated_at) VALUES (?, ?, ?)", (user_id, now_ms, now_ms))
                prof = {"username": None, "username_changed_at": None}
            if prof["username"] == clean:
                return {"ok": True, "user": self._build_user_dto(conn, user_id)}
            # Enforce cooldown only if user already had a username and changed it recently
            if prof["username"] and prof["username_changed_at"] is not None:
                elapsed = now_ms - int(prof["username_changed_at"])
                if elapsed < USERNAME_CHANGE_COOLDOWN_MS:
                    days_left = max(1, int((USERNAME_CHANGE_COOLDOWN_MS - elapsed) // (24 * 3600 * 1000)) + 1)
                    raise AuthError(f"Менять логин можно раз в 7 дней. Осталось примерно {days_left} дн.", 429, "username_cooldown")
            taken = conn.fetchone("SELECT user_id FROM user_profiles WHERE username = ? AND user_id != ?", (clean, user_id))
            if taken:
                raise AuthError(f"Логин @{clean} уже занят.", 409, "username_taken")
            changed_at = now_ms if prof["username"] else None  # Initial claim for Google user doesn't lock first rename
            conn.execute(
                "UPDATE user_profiles SET username = ?, username_changed_at = ?, updated_at = ? WHERE user_id = ?",
                (clean, changed_at, now_ms, user_id),
            )
            user_dto = self._build_user_dto(conn, user_id)

        self.audit.log("USERNAME_CHANGED", user_id=user_id, client_ip=client_ip)
        return {"ok": True, "user": user_dto}

    def refresh_session(self, refresh_token: str, client_ip: str = "") -> dict[str, Any]:
        raw = (refresh_token or "").strip()
        if not raw:
            raise AuthError("Отсутствует refresh-токен.", 401, "missing_refresh_token")
        token_hash = _hash_secret(raw)
        now_ms = self._now_ms()
        ip_hash = _hash_secret(client_ip)[:32] if client_ip else ""

        reuse_detected = False
        expired_detected = False
        with self.db.transaction() as conn:
            sess = conn.fetchone(
                """
                SELECT s.*, u.display_name, u.email, u.avatar_url, u.tier, u.license_category,
                       ai.provider_sub AS google_sub
                FROM sessions s
                JOIN users u ON u.id = s.user_id
                LEFT JOIN auth_identities ai ON ai.user_id = u.id AND ai.provider = 'google'
                WHERE s.refresh_token_hash = ?
                """,
                (token_hash,),
            )
            if not sess:
                raise AuthError("Недействительный refresh-токен.", 401, "invalid_refresh_token")

            # Refresh token reuse detection: if already revoked, revoke entire family and COMMIT!
            if sess["revoked_at"] is not None:
                conn.execute(
                    "UPDATE sessions SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL",
                    (now_ms, sess["family_id"]),
                )
                reuse_detected = True
            elif int(sess["expires_at"]) <= now_ms:
                conn.execute("UPDATE sessions SET revoked_at = ? WHERE id = ?", (now_ms, sess["id"]))
                expired_detected = True
            else:
                # Rotate refresh token atomically (old row revoked, new session in same family)
                upd_sess = conn.execute(
                    "UPDATE sessions SET revoked_at = ?, last_used_at = ? WHERE id = ? AND revoked_at IS NULL",
                    (now_ms, now_ms, sess["id"]),
                )
                if upd_sess.rowcount != 1:
                    conn.execute(
                        "UPDATE sessions SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL",
                        (now_ms, sess["family_id"]),
                    )
                    reuse_detected = True
                else:
                    new_session_id = str(uuid.uuid4())
                    new_refresh = f"sfr_{secrets.token_urlsafe(48)}"
                    new_refresh_hash = _hash_secret(new_refresh)
                    new_exp_ms = now_ms + REFRESH_TOKEN_TTL_SEC * 1000
                    conn.execute(
                        """
                        INSERT INTO sessions(id, user_id, device_id, refresh_token_hash, family_id, expires_at, revoked_at, created_at, last_used_at, ip_hash)
                        VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                        """,
                        (
                            new_session_id,
                            sess["user_id"],
                            sess["device_id"],
                            new_refresh_hash,
                            sess["family_id"],
                            new_exp_ms,
                            now_ms,
                            now_ms,
                            ip_hash,
                        ),
                    )
                    if sess["device_id"]:
                        conn.execute("UPDATE devices SET last_seen_at = ? WHERE id = ?", (now_ms, sess["device_id"]))

                    user_id = str(sess["user_id"])
                    google_sub = str(sess.get("google_sub") or "")
                    user_dto = self._build_user_dto(conn, user_id)

        if reuse_detected:
            raise AuthError(
                "Обнаружено повторное использование refresh-токена. Сессия отозвана в целях безопасности.",
                401,
                "refresh_token_reused",
            )
        if expired_detected:
            raise AuthError("Срок действия сессии истёк. Войдите снова.", 401, "refresh_expired")

        access_token, access_exp_ms = self._sign_access_token(user_id, new_session_id, google_sub)
        return {
            "accessToken": access_token,
            "accessTokenExpiresAtMs": access_exp_ms,
            "refreshToken": new_refresh,
            "refreshTokenExpiresAtMs": new_exp_ms,
            "sessionId": new_session_id,
            "sessionFamilyId": str(sess["family_id"] or new_session_id),
            "deviceId": sess["device_id"] or "",
            "user": user_dto,
        }

    def logout_session(self, user_id: str, session_id: str, all_devices: bool = False) -> None:
        now_ms = self._now_ms()
        with self.db.transaction() as conn:
            if all_devices:
                conn.execute(
                    "UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL",
                    (now_ms, user_id),
                )
            else:
                conn.execute(
                    "UPDATE sessions SET revoked_at = ? WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
                    (now_ms, session_id, user_id),
                )
