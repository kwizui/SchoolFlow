"""
Cryptographic Google ID Token verifier for School Flow 1.8.

Verifies directly on the backend (NEVER trusts client-supplied email/uid):
- JWT structure (header.payload.signature) & RS256 algorithm
- RSA signature against Google's official JWKS certificates (https://www.googleapis.com/oauth2/v3/certs)
  with bounded in-memory caching & automatic key rotation refresh
- Issuer (`iss` must be `https://accounts.google.com` or `accounts.google.com`)
- Audience (`aud` must match one of the configured `GOOGLE_OAUTH_CLIENT_IDS`)
- Expiration (`exp`) & issued-at (`iat`) with small clock skew tolerance
- Subject (`sub` — immutable unique Google account identifier)
- Nonce (`nonce` — bound to server-issued one-time nonce to prevent replay attacks)
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import threading
import time
import urllib.request
from dataclasses import dataclass
from typing import Any

# RFC 8017 §9.2 DigestInfo prefix for SHA-256
_SHA256_DIGEST_INFO_PREFIX = bytes.fromhex("3031300d060960864801650304020105000420")


@dataclass(frozen=True)
class RsaPublicKeyData:
    n: int
    e: int
    bit_length: int

    def verify_rs256(self, signature: bytes, message: bytes) -> bool:
        k = (self.bit_length + 7) // 8
        if len(signature) != k:
            return False
        s = int.from_bytes(signature, "big")
        if s >= self.n:
            return False
        m = pow(s, self.e, self.n)
        em = m.to_bytes(k, "big")
        digest = hashlib.sha256(message).digest()
        t = _SHA256_DIGEST_INFO_PREFIX + digest
        ps_len = k - len(t) - 3
        if ps_len < 8:
            return False
        expected = b"\x00\x01" + (b"\xff" * ps_len) + b"\x00" + t
        return hmac.compare_digest(em, expected)


GOOGLE_JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs"
VALID_ISSUERS = {"https://accounts.google.com", "accounts.google.com"}
CLOCK_SKEW_SECONDS = 60


class GoogleTokenVerificationError(ValueError):
    """Raised when a Google ID Token fails any cryptographic or claim check."""


@dataclass(frozen=True)
class VerifiedGoogleIdentity:
    sub: str
    email: str
    email_verified: bool
    name: str
    picture: str
    nonce: str
    aud: str
    iss: str
    exp: int


def _b64url_decode(segment: str) -> bytes:
    pad = "=" * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + pad)


def _jwk_to_rsa_public_key(jwk: dict[str, Any]) -> RsaPublicKeyData:
    if jwk.get("kty") != "RSA":
        raise GoogleTokenVerificationError("Unsupported JWK key type.")
    n = int.from_bytes(_b64url_decode(str(jwk["n"])), "big")
    e = int.from_bytes(_b64url_decode(str(jwk["e"])), "big")
    if n <= 0 or e <= 1:
        raise GoogleTokenVerificationError("Invalid RSA public key parameters.")
    return RsaPublicKeyData(n=n, e=e, bit_length=n.bit_length())


class GoogleIdTokenVerifier:
    """Verifies Google OpenID Connect RS256 ID tokens against Google JWKS."""

    def __init__(
        self,
        allowed_client_ids: set[str],
        jwks_url: str = GOOGLE_JWKS_URL,
        jwks_fetcher: Any | None = None,
        clock: Any = time.time,
    ) -> None:
        self.allowed_client_ids = {c.strip() for c in allowed_client_ids if c and c.strip()}
        self.jwks_url = jwks_url
        self._jwks_fetcher = jwks_fetcher or self._fetch_google_jwks
        self._clock = clock
        self._lock = threading.RLock()
        self._keys_by_kid: dict[str, RsaPublicKeyData] = {}
        self._cache_expires_at: float = 0.0
        self._last_fetch_at: float = 0.0

    def is_configured(self) -> bool:
        return bool(self.allowed_client_ids)

    def _fetch_google_jwks(self) -> tuple[dict[str, RsaPublicKeyData], int]:
        req = urllib.request.Request(
            self.jwks_url,
            headers={"Accept": "application/json", "User-Agent": "SchoolFlow-Backend/2.9-beta"},
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            cc = resp.headers.get("Cache-Control", "")
        ttl = 3600
        for part in cc.split(","):
            part = part.strip().lower()
            if part.startswith("max-age="):
                try:
                    ttl = max(300, min(86400, int(part.split("=", 1)[1])))
                except ValueError:
                    pass
        data = json.loads(raw)
        keys: dict[str, RsaPublicKeyData] = {}
        for jwk in data.get("keys", []):
            kid = str(jwk.get("kid") or "").strip()
            if kid and jwk.get("kty") == "RSA":
                keys[kid] = _jwk_to_rsa_public_key(jwk)
        if not keys:
            raise GoogleTokenVerificationError("Google JWKS returned no usable RSA keys.")
        return keys, ttl

    def _get_public_key(self, kid: str) -> RsaPublicKeyData:
        now = float(self._clock())
        with self._lock:
            if now < self._cache_expires_at and kid in self._keys_by_kid:
                return self._keys_by_kid[kid]
            if self._keys_by_kid and (now - self._last_fetch_at) < 60.0:
                raise GoogleTokenVerificationError("Unknown Google signing key (kid).")
        keys, ttl = self._jwks_fetcher()
        with self._lock:
            self._keys_by_kid = keys
            self._cache_expires_at = now + ttl
            self._last_fetch_at = now
            key = self._keys_by_kid.get(kid)
        if key is None:
            raise GoogleTokenVerificationError("Unknown Google signing key (kid).")
        return key

    def verify(self, id_token: str, expected_nonce: str) -> VerifiedGoogleIdentity:
        if not self.allowed_client_ids:
            raise GoogleTokenVerificationError(
                "GOOGLE_OAUTH_CLIENT_IDS не настроен на сервере. Укажите Web Client ID в конфигурации сервера."
            )
        token = (id_token or "").strip()
        parts = token.split(".")
        if len(parts) != 3:
            raise GoogleTokenVerificationError("Некорректный формат Google ID Token.")

        try:
            header = json.loads(_b64url_decode(parts[0]).decode("utf-8"))
            payload = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
            signature = _b64url_decode(parts[2])
        except Exception as exc:
            raise GoogleTokenVerificationError("Не удалось декодировать Google ID Token.") from exc

        if header.get("alg") != "RS256":
            raise GoogleTokenVerificationError("Поддерживается только алгоритм подписи RS256.")
        kid = str(header.get("kid") or "").strip()
        if not kid:
            raise GoogleTokenVerificationError("Отсутствует идентификатор ключа подписи (kid).")

        pub_key = self._get_public_key(kid)
        signing_input = f"{parts[0]}.{parts[1]}".encode("ascii")
        if not pub_key.verify_rs256(signature, signing_input):
            raise GoogleTokenVerificationError("Подпись Google ID Token недействительна.")

        now = int(self._clock())
        iss = str(payload.get("iss") or "").strip()
        if iss not in VALID_ISSUERS:
            raise GoogleTokenVerificationError("Недопустимый issuer Google ID Token.")

        aud = str(payload.get("aud") or "").strip()
        if aud not in self.allowed_client_ids:
            raise GoogleTokenVerificationError("Недопустимый audience (client_id) Google ID Token.")

        try:
            exp = int(payload.get("exp") or 0)
            iat = int(payload.get("iat") or 0)
        except (TypeError, ValueError) as exc:
            raise GoogleTokenVerificationError("Некорректные временные метки токена.") from exc

        if exp <= now - CLOCK_SKEW_SECONDS:
            raise GoogleTokenVerificationError("Срок действия Google ID Token истёк.")
        if iat > now + CLOCK_SKEW_SECONDS:
            raise GoogleTokenVerificationError("Токен выпущен в будущем (некорректный iat).")

        token_nonce = str(payload.get("nonce") or "").strip()
        if not expected_nonce or not token_nonce:
            raise GoogleTokenVerificationError("Отсутствует обязательный nonce в Google ID Token.")
        # Accept either raw nonce or SHA-256 hex digest of raw nonce (Android Credential Manager supports both)
        import hashlib, hmac
        expected_sha256 = hashlib.sha256(expected_nonce.encode("utf-8")).hexdigest()
        if not (
            hmac.compare_digest(token_nonce, expected_nonce)
            or hmac.compare_digest(token_nonce, expected_sha256)
        ):
            raise GoogleTokenVerificationError("Несовпадение nonce Google ID Token.")

        sub = str(payload.get("sub") or "").strip()
        if not sub:
            raise GoogleTokenVerificationError("Отсутствует Google Subject ID (sub).")

        email = str(payload.get("email") or "").strip().lower()
        email_verified = bool(payload.get("email_verified", False))
        name = str(payload.get("name") or "").strip() or (email.split("@")[0] if "@" in email else "Пользователь")
        picture = str(payload.get("picture") or "").strip()

        return VerifiedGoogleIdentity(
            sub=sub,
            email=email,
            email_verified=email_verified,
            name=name,
            picture=picture,
            nonce=expected_nonce,
            aud=aud,
            iss=iss,
            exp=exp,
        )
