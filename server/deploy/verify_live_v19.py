#!/usr/bin/env python3
"""
Live end-to-end verification for Skull Flow backend (1.9.x legacy through 2.3.5-alpha+).
Supports HTTPS/WSS with strict TLS certificate verification and version/schema checks.

Usage:
  python3 server/deploy/verify_live_v19.py https://api.example.com \
      --expected-version 2.3.5-alpha --min-schema 8 --require-https --require-calls --require-gemini
"""
from __future__ import annotations

import argparse
import base64
import json
import os
import secrets
import socket
import ssl
import struct
import sys
import urllib.error
import urllib.parse
import urllib.request

MIN_PNG = (
    b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
    b"\x08\x02\x00\x00\x00\x90wS\xde\x00\x00\x00\x0cIDATx\x9cc`\x00\x00\x00"
    b"\x02\x00\x01\xe2!\xbc3\x00\x00\x00\x00IEND\xaeB`\x82"
)
MIN_M4A = b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isom" + b"\x00" * 256
MIN_MP4 = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isommp41" + b"\x00" * 512


def req_json(base: str, method: str, path: str, body=None, token: str | None = None, extra_headers=None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            raw = r.read().decode("utf-8")
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw}


def upload_media(base: str, token: str, conv_id: str, kind: str, mime: str, filename: str, payload_bytes: bytes,
                 duration_ms: int = 0, width: int = 0, height: int = 0):
    params = urllib.parse.urlencode({
        "kind": kind,
        "conversationId": conv_id,
        "filename": filename,
        "durationMs": duration_ms,
        "width": width,
        "height": height,
    })
    req = urllib.request.Request(
        f"{base}/v1/media/upload?{params}",
        data=payload_bytes,
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": mime,
            "Content-Length": str(len(payload_bytes)),
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode("utf-8"))


def download_media(base: str, token: str, media_id: str, byte_range: str | None = None):
    headers = {"Authorization": f"Bearer {token}"}
    if byte_range:
        headers["Range"] = byte_range
    req = urllib.request.Request(f"{base}/v1/media/{media_id}", headers=headers, method="GET")
    with urllib.request.urlopen(req, timeout=15) as r:
        return r.status, r.headers, r.read()


def ws_connect_and_read_one(base: str, token: str):
    parsed = urllib.parse.urlsplit(base)
    host = parsed.hostname
    use_tls = parsed.scheme == "https"
    port = parsed.port or (443 if use_tls else 80)
    raw_sock = socket.create_connection((host, port), timeout=10)
    if use_tls:
        ctx = ssl.create_default_context()
        sock = ctx.wrap_socket(raw_sock, server_hostname=host)
    else:
        sock = raw_sock
    key = base64.b64encode(os.urandom(16)).decode()
    path = f"/v1/ws?token={urllib.parse.quote(token)}&sinceSeq=0"
    host_hdr = host if (use_tls and port == 443) or (not use_tls and port == 80) else f"{host}:{port}"
    handshake = (
        f"GET {path} HTTP/1.1\r\n"
        f"Host: {host_hdr}\r\n"
        f"Upgrade: websocket\r\n"
        f"Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        f"Sec-WebSocket-Version: 13\r\n\r\n"
    )
    sock.sendall(handshake.encode("ascii"))
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(4096)
        if not chunk:
            raise EOFError("WebSocket handshake closed unexpectedly")
        buf += chunk
    head, rest = buf.split(b"\r\n\r\n", 1)
    assert b"101 " in head.splitlines()[0], f"WS handshake failed: {head!r}"
    return sock, rest


def ws_recv_frame(sock, leftover: bytes = b""):
    buf = bytearray(leftover)

    def read_exact(n: int) -> bytes:
        while len(buf) < n:
            chunk = sock.recv(4096)
            if not chunk:
                raise EOFError("WS closed")
            buf.extend(chunk)
        out = bytes(buf[:n])
        del buf[:n]
        return out

    _, b2 = read_exact(2)
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack("!H", read_exact(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", read_exact(8))[0]
    payload = read_exact(length)
    return payload.decode("utf-8", errors="replace"), bytes(buf)


def parse_args():
    p = argparse.ArgumentParser(description="Verify a running Skull Flow backend.")
    p.add_argument("base_url", nargs="?", default="https://api.example.com")
    p.add_argument("--expected-version", default="")
    p.add_argument("--expected-cdz-prompt", default="")
    p.add_argument("--min-schema", type=int, default=8)
    p.add_argument("--require-https", action="store_true")
    p.add_argument("--require-calls", action="store_true")
    p.add_argument("--require-gemini", action="store_true")
    p.add_argument("--require-cdz-verify", action="store_true")
    p.add_argument("--skip-social", action="store_true")
    return p.parse_args()


def main():
    args = parse_args()
    base = args.base_url.rstrip("/")
    print(f"=== Verifying Skull Flow backend: {base} ===")

    if args.require_https:
        assert base.startswith("https://"), f"HTTPS is required, got: {base}"
        parsed = urllib.parse.urlsplit(base)
        host = parsed.hostname
        port = parsed.port or 443
        import datetime
        with socket.create_connection((host, port), timeout=10) as raw:
            with ssl.create_default_context().wrap_socket(raw, server_hostname=host) as tls:
                cert = tls.getpeercert()
                not_after = ssl.cert_time_to_seconds(cert["notAfter"])
                days_left = (not_after - datetime.datetime.now(datetime.timezone.utc).timestamp()) / 86400.0
                print(f"[OK] TLS {tls.version()} cert valid for {days_left:.1f} days ({host})")
                assert days_left >= 7.0, f"TLS certificate expiring soon: {days_left:.1f} days left"

    st, health = req_json(base, "GET", "/v1/health")
    assert st == 200, f"Health check failed: {st} {health}"
    cloud = health.get("cloud", {})
    gemini = (health.get("providers") or {}).get("gemini") or {}
    version = str(health.get("version", ""))
    cdz_prompt_ver = str(health.get("cdzPromptVersion", ""))
    schema_ver = int(cloud.get("schemaVersion", 0))
    print(
        f"Health: version={version} cdzPromptVersion={cdz_prompt_ver or '-'} schemaVersion={schema_ver} dialect={cloud.get('databaseDialect')} "
        f"ws={cloud.get('websocketEnabled')} voiceCallsEnabled={cloud.get('voiceCallsEnabled')} "
        f"geminiConfigured={gemini.get('configured')} geminiActivated={gemini.get('cloudProviderActivated')} "
        f"gatewayActive={gemini.get('gatewayActive')}"
    )

    if args.expected_version:
        assert version == args.expected_version, f"Version mismatch: expected '{args.expected_version}', got '{version}'"
    if args.expected_cdz_prompt:
        assert cdz_prompt_ver == args.expected_cdz_prompt, (
            f"cdzPromptVersion mismatch: expected '{args.expected_cdz_prompt}', got '{cdz_prompt_ver}'"
        )
    assert schema_ver >= args.min_schema, f"Schema too old: expected >= {args.min_schema}, got {schema_ver}"
    assert cloud.get("websocketEnabled") is True, f"WebSocket disabled: {cloud}"
    if args.require_calls:
        assert cloud.get("voiceCallsEnabled") is True, f"voiceCallsEnabled is not true: {cloud}"
    if args.require_gemini:
        assert gemini.get("configured") is True and gemini.get("cloudProviderActivated") is True, (
            f"Gemini gateway is not configured/activated: {gemini}"
        )

    # Protected Gemini gateway route must exist (401 without Bearer token, never 404).
    gw_st, gw_body = req_json(
        base, "POST", "/v1beta/models/gemini-3.5-flash-lite:generateContent",
        {"contents": [{"role": "user", "parts": [{"text": "ping"}]}]},
    )
    assert gw_st == 401, f"Expected 401 on unauthenticated Gemini gateway, got {gw_st}: {gw_body}"
    print("[OK] Gemini gateway route exists and requires auth (401)")

    # Voice calls route check (426 on HTTP, 401 on HTTPS without auth — never 404 on >= 2.0 backend).
    call_st, call_body = req_json(base, "GET", "/v1/calls/current")
    if base.startswith("https://"):
        assert call_st == 401, f"Expected 401 on unauthenticated HTTPS /v1/calls/current, got {call_st}: {call_body}"
        print("[OK] /v1/calls/current exists over HTTPS and requires auth (401)")
    elif args.min_schema >= 7:
        assert call_st == 426, f"Expected 426 call_tls_required on HTTP /v1/calls/current, got {call_st}: {call_body}"
        print("[OK] /v1/calls/current enforces HTTPS (426)")

    if args.require_cdz_verify:
        cdz_st, cdz_body = req_json(base, "POST", "/v1/cdz/verify", {"question": {"type": "MATCHING"}})
        assert cdz_st == 401, f"Expected 401 on unauthenticated /v1/cdz/verify, got {cdz_st}: {cdz_body}"
        print("[OK] /v1/cdz/verify exists and requires auth (401)")

    if args.skip_social:
        print("=== HEALTH & ROUTE CHECKS PASSED ===")
        return

    suffix = secrets.token_hex(4)
    u_a = f"smoke_a_{suffix}"
    u_b = f"smoke_b_{suffix}"
    pw = "SmokeTest123!"
    tok_a = tok_b = None
    ws_sock = None

    try:
        st, ra = req_json(base, "POST", "/v1/auth/register-account", {
            "username": u_a, "password": pw, "confirmPassword": pw, "displayName": "Smoke Alice"
        })
        assert st in (200, 201), f"Register A failed: {st} {ra}"
        tok_a = ra["accessToken"]
        uid_a = ra["user"]["id"]

        st, rb = req_json(base, "POST", "/v1/auth/register-account", {
            "username": u_b, "password": pw, "confirmPassword": pw, "displayName": "Smoke Bob"
        })
        assert st in (200, 201), f"Register B failed: {st} {rb}"
        tok_b = rb["accessToken"]
        uid_b = rb["user"]["id"]
        print(f"[OK] Registered @{u_a} & @{u_b}")

        st, la = req_json(base, "POST", "/v1/auth/password/login", {"login": u_a, "password": pw})
        assert st == 200 and la.get("accessToken"), f"Login failed: {st} {la}"
        st, ref = req_json(base, "POST", "/v1/auth/refresh", {"refreshToken": la["refreshToken"]})
        assert st == 200 and ref.get("accessToken"), f"Refresh failed: {st} {ref}"
        tok_a = ref["accessToken"]
        print("[OK] Password login & refresh token rotation")

        if base.startswith("https://"):
            st, cur_call = req_json(base, "GET", "/v1/calls/current", token=tok_a)
            assert st == 200 and "enabled" in cur_call, f"Authenticated /v1/calls/current failed: {st} {cur_call}"
            if args.require_calls:
                assert cur_call["enabled"] is True, f"Calls disabled for authenticated user: {cur_call}"
            print("[OK] Authenticated /v1/calls/current over HTTPS")

        if args.require_cdz_verify:
            q_match = {
                "type": "MATCHING",
                "matchingSources": [{"id": "l1", "text": "Third Conditional"}, {"id": "l2", "text": "Second Conditional"}],
                "matchingTargets": [{"id": "r1", "text": "If I had known"}, {"id": "r2", "text": "If I knew"}],
            }
            st, bad = req_json(base, "POST", "/v1/cdz/verify", {
                "question": q_match,
                "answer": {"kind": "empty"},
                "explanation": "Third Conditional",
                "recheckAgrees": True,
            }, token=tok_a)
            assert st == 200 and bad.get("status") == "FAILED" and bad.get("formatValid") is False and bad.get("guaranteedCorrect") is False, (
                f"Expected FAILED prose-only matching check, got {st} {bad}"
            )
            st, good = req_json(base, "POST", "/v1/cdz/verify", {
                "question": q_match,
                "answer": {"kind": "matching", "pairs": {"l1": "r1", "l2": "r2"}},
                "explanation": "Both pairs match.",
                "recheckAgrees": True,
            }, token=tok_a)
            assert st == 200 and good.get("status") == "COMPLETED" and good.get("formatValid") is True and good.get("guaranteedCorrect") is False, (
                f"Expected COMPLETED matching check, got {st} {good}"
            )
            print(f"[OK] /v1/cdz/verify strict matching contract verified (promptVersion={good.get('promptVersion')})")

        st, lk = req_json(base, "GET", f"/v1/users/lookup?username={u_b}", token=tok_a)
        assert st == 200 and lk.get("userId") == uid_b, f"Lookup failed: {st} {lk}"
        st, fr = req_json(base, "POST", "/v1/friends/requests", {"targetUserId": uid_b, "message": "hi"}, token=tok_a)
        assert st == 201, f"Friend request failed: {st} {fr}"
        st, acc = req_json(base, "POST", f"/v1/friends/requests/{fr['id']}/accept", {}, token=tok_b)
        assert st == 200, f"Friend accept failed: {st} {acc}"
        print("[OK] Friend lookup, request & accept")

        ws_sock, ws_rest = ws_connect_and_read_one(base, tok_b)
        hello, ws_rest = ws_recv_frame(ws_sock, ws_rest)
        assert "HELLO" in hello, f"Missing WS HELLO: {hello}"

        st, conv = req_json(base, "POST", "/v1/social/conversations/direct", {"friendUserId": uid_b}, token=tok_a)
        assert st == 200, f"Direct conv failed: {st} {conv}"
        conv_id = conv["id"]

        marker = f"Smoke check {version or 'live'}"
        st, m_txt = req_json(base, "POST", f"/v1/social/conversations/{conv_id}/messages", {
            "clientMessageId": f"txt_{suffix}", "messageType": "TEXT", "bodyText": marker
        }, token=tok_a)
        assert st == 201, f"Text send failed: {st} {m_txt}"

        ws_msg = ""
        for _ in range(6):
            frame, ws_rest = ws_recv_frame(ws_sock, ws_rest)
            if "MESSAGE_NEW" in frame and marker in frame:
                ws_msg = frame
                break
        assert ws_msg, "WS delivery of MESSAGE_NEW not received"
        proto = "WSS (TLS)" if base.startswith("https://") else "WS"
        print(f"[OK] TEXT message sent & delivered live over {proto}")

        st, v_up = upload_media(base, tok_a, conv_id, "VOICE", "audio/mp4", "voice.m4a", MIN_M4A, duration_ms=3400)
        assert st in (200, 201), f"Voice upload failed: {st} {v_up}"
        st, m_voice = req_json(base, "POST", f"/v1/social/conversations/{conv_id}/messages", {
            "clientMessageId": f"voice_{suffix}", "messageType": "VOICE", "attachmentIds": [v_up["mediaId"]]
        }, token=tok_a)
        assert st in (200, 201), f"Voice message failed: {st} {m_voice}"
        dl_st, _, dl_bytes = download_media(base, tok_b, v_up["mediaId"])
        assert dl_st == 200 and dl_bytes == MIN_M4A, f"Voice download failed: {dl_st} len={len(dl_bytes)}"
        print("[OK] VOICE upload, send & authenticated download")

        st, p_up = upload_media(base, tok_a, conv_id, "PHOTO", "image/png", "photo.png", MIN_PNG, width=1, height=1)
        assert st in (200, 201), f"Photo upload failed: {st} {p_up}"
        st, m_photo = req_json(base, "POST", f"/v1/social/conversations/{conv_id}/messages", {
            "clientMessageId": f"photo_{suffix}", "messageType": "PHOTO", "bodyText": "Доска", "attachmentIds": [p_up["mediaId"]]
        }, token=tok_a)
        assert st in (200, 201), f"Photo message failed: {st} {m_photo}"
        dl_st, _, dl_bytes = download_media(base, tok_b, p_up["mediaId"])
        assert dl_st == 200 and dl_bytes == MIN_PNG, f"Photo download failed: {dl_st}"
        print("[OK] PHOTO upload, send & authenticated download")

        st, vid_up = upload_media(base, tok_a, conv_id, "VIDEO", "video/mp4", "clip.mp4", MIN_MP4, duration_ms=5000, width=1280, height=720)
        assert st in (200, 201), f"Video upload failed: {st} {vid_up}"
        st, m_vid = req_json(base, "POST", f"/v1/social/conversations/{conv_id}/messages", {
            "clientMessageId": f"video_{suffix}", "messageType": "VIDEO", "bodyText": "Опыт", "attachmentIds": [vid_up["mediaId"]]
        }, token=tok_a)
        assert st in (200, 201), f"Video message failed: {st} {m_vid}"
        dl_st, _, dl_chunk = download_media(base, tok_b, vid_up["mediaId"], byte_range="bytes=0-127")
        assert dl_st == 206 and len(dl_chunk) == 128 and dl_chunk == MIN_MP4[:128], f"Video Range download failed: {dl_st}"
        print("[OK] VIDEO upload, send & HTTP 206 Range streaming download")

        print(f"=== ALL LIVE BACKEND CHECKS PASSED ({version}) ===")
    finally:
        if ws_sock:
            try:
                ws_sock.close()
            except Exception:
                pass
        if tok_a:
            req_json(base, "DELETE", "/v1/account", token=tok_a)
        if tok_b:
            req_json(base, "DELETE", "/v1/account", token=tok_b)
        print("[OK] Cleaned up temporary smoke-test accounts")


if __name__ == "__main__":
    main()
