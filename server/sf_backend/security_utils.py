"""
Security utilities for Skull Flow 1.9 Beta:
- Strict @username validation with reserved-name protection and homoglyph/spoofing rejection.
- Memory-hard password hashing (Argon2id when argon2-cffi is installed, else stdlib hashlib.scrypt)
  with unique cryptographic per-user salts and constant-time verification.
- Sanitized security audit logger (NEVER records passwords, tokens, or personal chat contents).
"""

from __future__ import annotations

import hashlib
import hmac
import json
import re
import secrets
import time
import unicodedata
from typing import Any

from .db import DatabaseService

try:
    from argon2 import PasswordHasher as _Argon2Hasher  # type: ignore
    from argon2.exceptions import VerifyMismatchError as _Argon2Mismatch  # type: ignore

    _ARGON2_HASHER = _Argon2Hasher(time_cost=2, memory_cost=65536, parallelism=2, hash_len=32, salt_len=16)
except ImportError:  # pragma: no cover - stdlib scrypt fallback
    _ARGON2_HASHER = None
    _Argon2Mismatch = Exception


USERNAME_MIN_LEN = 3
USERNAME_MAX_LEN = 24
_USERNAME_ASCII_RE = re.compile(r"^[a-z][a-z0-9_.]{2,23}$")
_EMAIL_RE = re.compile(r"^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,24}$")

# Reserved system & brand handles + visual skeleton protection
RESERVED_USERNAMES = frozenset({
    "admin", "administrator", "root", "system", "sysadmin", "support", "help", "helpdesk",
    "moderator", "mod", "staff", "official", "verified", "security", "safety", "privacy",
    "abuse", "billing", "payments", "subscription", "subscriptions",
    "skullflow", "schoolflow", "skull_flow", "school_flow", "skull.flow", "school.flow",
    "skullflow_ai", "schoolflow_ai", "skullflow_bot", "schoolflow_bot", "sf_admin", "sf_support",
    "bot", "ai", "assistant", "mesh", "mes", "mosru", "gosuslugi", "google", "apple",
    "api", "auth", "login", "register", "signup", "signin", "logout", "account", "accounts",
    "profile", "profiles", "settings", "connect", "chats", "chat", "friends", "friend",
    "messages", "message", "schedule", "homework", "grades", "widgets", "media", "cloud",
    "null", "none", "undefined", "anonymous", "deleted", "unknown", "everyone", "all", "me", "self",
})

# Visual confusable skeleton mapping for brand/system impersonation checks (l/1/i share identical vertical stroke!)
_SKELETON_MAP = str.maketrans({
    "0": "o",
    "1": "i",
    "l": "i",
    "3": "e",
    "4": "a",
    "5": "s",
    "7": "t",
    "8": "b",
    "_": "",
    ".": "",
})

_PROTECTED_SKELETONS = frozenset({
    "admin", "administrator", "root", "system", "support", "moderator",
    "skuiifiow", "schooifiow", "skuiifiowofficiai", "schooifiowofficiai",
    "skuiifiowsupport", "schooifiowsupport", "skuiifiowadmin", "schooifiowadmin",
    "security", "officiai", "staff",
})


class ValidationError(ValueError):
    def __init__(self, message: str, code: str = "validation_error", status_code: int = 400) -> None:
        super().__init__(message)
        self.code = code
        self.status_code = status_code


def _visual_skeleton(ascii_lower: str) -> str:
    s = ascii_lower.replace("rn", "m").replace("vv", "w").replace("ii", "ll")
    return s.translate(_SKELETON_MAP)


def normalize_and_validate_username(raw: str) -> str:
    """
    Normalizes an input handle (strips leading '@', trims whitespace, lowercases)
    and enforces strict security rules:
    - Pure ASCII only (rejects Cyrillic/Greek/Unicode homoglyphs and zero-width chars).
    - Length 3..24, starts with a letter [a-z], allowed chars [a-z0-9_.].
    - No trailing '.'/'_' and no consecutive '..' or '__' or '._'/'_.'.
    - Rejects reserved system names and visual spoofing skeletons (e.g. skul1f1ow, adm1n).
    """
    if not isinstance(raw, str):
        raise ValidationError("Укажите корректный логин.", "invalid_username")
    text = raw.strip()
    if text.startswith("@"):
        text = text[1:]

    # Reject zero-width / control / non-ASCII characters explicitly (homoglyph protection!)
    for ch in text:
        cat = unicodedata.category(ch)
        if cat.startswith(("C", "Z")) or ord(ch) > 127:
            raise ValidationError(
                "Логин может содержать только латинские буквы (a–z), цифры (0–9), «_» и «.».",
                "invalid_username_charset",
            )

    clean = text.lower()
    if len(clean) < USERNAME_MIN_LEN or len(clean) > USERNAME_MAX_LEN:
        raise ValidationError(
            f"Длина логина должна быть от {USERNAME_MIN_LEN} до {USERNAME_MAX_LEN} символов.",
            "invalid_username_length",
        )
    if not _USERNAME_ASCII_RE.match(clean):
        raise ValidationError(
            "Логин должен начинаться с латинской буквы и содержать только a–z, 0–9, «_» и «.».",
            "invalid_username_format",
        )
    if clean.endswith((".", "_")):
        raise ValidationError("Логин не может заканчиваться точкой или подчёркиванием.", "invalid_username_format")
    if ".." in clean or "__" in clean or "._" in clean or "_." in clean:
        raise ValidationError("Логин не может содержать два спецсимвола подряд.", "invalid_username_format")

    if clean in RESERVED_USERNAMES or _visual_skeleton(clean) in _PROTECTED_SKELETONS:
        raise ValidationError("Этот логин зарезервирован системой. Выберите другой.", "username_reserved")

    return clean


def validate_password_strength(password: str, confirm: str | None = None) -> None:
    if not isinstance(password, str) or len(password) < 8 or len(password) > 128:
        raise ValidationError("Пароль должен содержать от 8 до 128 символов.", "weak_password")
    if confirm is not None and password != confirm:
        raise ValidationError("Пароли не совпадают.", "password_mismatch")
    has_letter = any(ch.isalpha() for ch in password)
    has_digit_or_sym = any(ch.isdigit() or not ch.isalnum() for ch in password)
    if not (has_letter and has_digit_or_sym):
        raise ValidationError(
            "Пароль должен содержать хотя бы одну букву и одну цифру или спецсимвол.",
            "weak_password",
        )


def validate_recovery_email(raw: str) -> str:
    clean = (raw or "").strip().lower()
    if not clean:
        return ""
    if len(clean) > 160 or not _EMAIL_RE.match(clean):
        raise ValidationError("Укажите корректный адрес электронной почты.", "invalid_email")
    return clean


def hash_password(password: str) -> tuple[str, dict[str, Any], str, str]:
    """
    Hashes password using Argon2id if installed, otherwise stdlib memory-hard scrypt.
    Returns `(algo, params_dict, salt_hex, hash_hex)`.
    """
    salt = secrets.token_bytes(16)
    salt_hex = salt.hex()
    if _ARGON2_HASHER is not None:
        encoded = _ARGON2_HASHER.hash(password)
        return "argon2id", {"t": 2, "m": 65536, "p": 2}, salt_hex, encoded

    # Python stdlib memory-hard scrypt (N=16384, r=8, p=1 -> 16 MiB work factor, fast on VPS, strong vs GPU)
    n, r, p, dklen = 16384, 8, 1, 32
    dk = hashlib.scrypt(password.encode("utf-8"), salt=salt, n=n, r=r, p=p, dklen=dklen)
    return "scrypt", {"n": n, "r": r, "p": p, "dklen": dklen}, salt_hex, dk.hex()


def verify_password(password: str, algo: str, params_json: str, salt_hex: str, stored_hash: str) -> bool:
    if not password or not stored_hash:
        return False
    try:
        params = json.loads(params_json) if params_json else {}
    except Exception:
        params = {}
    if algo == "argon2id":
        if _ARGON2_HASHER is None:
            return False
        try:
            return bool(_ARGON2_HASHER.verify(stored_hash, password))
        except _Argon2Mismatch:
            return False
        except Exception:
            return False
    if algo == "scrypt":
        n = int(params.get("n", 16384))
        r = int(params.get("r", 8))
        p = int(params.get("p", 1))
        dklen = int(params.get("dklen", 32))
        dk = hashlib.scrypt(
            password.encode("utf-8"),
            salt=bytes.fromhex(salt_hex),
            n=n,
            r=r,
            p=p,
            dklen=dklen,
        )
        return hmac.compare_digest(dk.hex(), stored_hash)
    if algo == "pbkdf2_sha256":
        iterations = int(params.get("iterations", 260000))
        dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), bytes.fromhex(salt_hex), iterations)
        return hmac.compare_digest(dk.hex(), stored_hash)
    return False


def hash_ip(ip: str) -> str:
    clean = (ip or "").strip()
    if not clean:
        return ""
    return hashlib.sha256(clean.encode("utf-8")).hexdigest()[:32]


def canonical_pair(u1: str, u2: str) -> tuple[str, str]:
    return (u1, u2) if u1 < u2 else (u2, u1)


class AuditLogger:
    """
    Records security events into `audit_logs`.
    Strictly strips any sensitive keys (password, token, body, text, secret, code).
    """

    _FORBIDDEN_KEYS = frozenset({
        "password", "passwordHash", "token", "accessToken", "refreshToken",
        "secret", "code", "body", "bodyText", "messageText", "content", "email",
    })

    def __init__(self, db: DatabaseService, clock: Any = time.time) -> None:
        self.db = db
        self._clock = clock

    def log(
        self,
        event_type: str,
        user_id: str | None = None,
        client_ip: str = "",
        outcome: str = "OK",
        meta: dict[str, Any] | None = None,
    ) -> None:
        safe_meta = {
            str(k)[:48]: str(v)[:120]
            for k, v in (meta or {}).items()
            if k not in self._FORBIDDEN_KEYS and not str(k).lower().endswith(("token", "secret", "password"))
        }
        now_ms = int(self._clock() * 1000)
        try:
            with self.db.transaction() as conn:
                conn.execute(
                    """
                    INSERT INTO audit_logs(user_id, actor_ip_hash, event_type, outcome, meta_json, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    (user_id, hash_ip(client_ip), event_type[:64], outcome[:32], json.dumps(safe_meta, ensure_ascii=False), now_ms),
                )
        except Exception:
            pass
