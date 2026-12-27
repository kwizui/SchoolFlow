"""
Database Service for School Flow 1.8.

- Primary production backend: PostgreSQL 18 (psycopg3, bound strictly to 127.0.0.1).
- Local test / development backend: SQLite WAL (zero external dependencies for fast unit tests).
- 100% parameterized queries (? translated safely to %s on PostgreSQL).
- Atomic transactions, versioned migrations (schema_migrations), foreign keys with
  ON DELETE CASCADE, unique constraints, and composite indexes across all normalized tables.
"""

from __future__ import annotations

import contextlib
import re
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any, Iterator

try:
    import psycopg
    from psycopg.rows import dict_row
except ImportError:  # pragma: no cover - local dev without psycopg installed
    psycopg = None
    dict_row = None


_QMARK_RE = re.compile(r"\?")


def _to_pg_sql(sql: str) -> str:
    """Translate DB-API '?' placeholders to psycopg '%s' safely outside single-quoted literals."""
    out: list[str] = []
    in_quote = False
    i = 0
    n = len(sql)
    while i < n:
        ch = sql[i]
        if ch == "'":
            out.append(ch)
            if in_quote and i + 1 < n and sql[i + 1] == "'":
                out.append("'")
                i += 2
                continue
            in_quote = not in_quote
        elif ch == "?" and not in_quote:
            out.append("%s")
        elif ch == "%" and not in_quote:
            out.append("%%")
        else:
            out.append(ch)
        i += 1
    return "".join(out)


class DictCursorResult:
    """Uniform row/cursor wrapper over PostgreSQL and SQLite."""

    def __init__(self, rows: list[dict[str, Any]], rowcount: int = 0, lastrowid: int | None = None) -> None:
        self._rows = rows
        self.rowcount = rowcount
        self.lastrowid = lastrowid

    def fetchone(self) -> dict[str, Any] | None:
        return self._rows[0] if self._rows else None

    def fetchall(self) -> list[dict[str, Any]]:
        return list(self._rows)


class DbConnection:
    """Unified parameterized connection wrapper for PostgreSQL & SQLite."""

    def __init__(self, raw: Any, dialect: str) -> None:
        self._raw = raw
        self.dialect = dialect  # "postgresql" | "sqlite"

    def execute(self, sql: str, params: tuple[Any, ...] | list[Any] = ()) -> DictCursorResult:
        if self.dialect == "postgresql":
            pg_sql = _to_pg_sql(sql)
            with self._raw.cursor(row_factory=dict_row) as cur:
                cur.execute(pg_sql, tuple(params))
                rows = cur.fetchall() if cur.description is not None else []
                return DictCursorResult(rows=rows, rowcount=cur.rowcount)
        cur = self._raw.execute(sql, tuple(params))
        if cur.description is not None:
            cols = [d[0] for d in cur.description]
            rows = [dict(zip(cols, r)) for r in cur.fetchall()]
        else:
            rows = []
        return DictCursorResult(rows=rows, rowcount=cur.rowcount, lastrowid=cur.lastrowid)

    def fetchone(self, sql: str, params: tuple[Any, ...] | list[Any] = ()) -> dict[str, Any] | None:
        return self.execute(sql, params).fetchone()

    def fetchall(self, sql: str, params: tuple[Any, ...] | list[Any] = ()) -> list[dict[str, Any]]:
        return self.execute(sql, params).fetchall()

    def executescript(self, script: str) -> None:
        if self.dialect == "postgresql":
            with self._raw.cursor() as cur:
                for stmt in _split_sql_statements(script):
                    cur.execute(stmt)
        else:
            for stmt in _split_sql_statements(script):
                self._raw.execute(stmt)


def _split_sql_statements(script: str) -> list[str]:
    statements: list[str] = []
    buf: list[str] = []
    in_quote = False
    for line in script.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("--"):
            continue
        for ch in line:
            if ch == "'":
                in_quote = not in_quote
            buf.append(ch)
            if ch == ";" and not in_quote:
                stmt = "".join(buf).strip().rstrip(";").strip()
                if stmt:
                    statements.append(stmt)
                buf.clear()
        buf.append("\n")
    rem = "".join(buf).strip().rstrip(";").strip()
    if rem:
        statements.append(rem)
    return statements


def _migration_1_sql(dialect: str) -> str:
    """
    Migration 1: Full normalized relational schema for School Flow 1.8.
    All 18+ core tables with primary keys, foreign keys (ON DELETE CASCADE),
    unique constraints, soft-delete tombstones, versioning, and indexes.
    """
    seq_pk = "BIGSERIAL PRIMARY KEY" if dialect == "postgresql" else "INTEGER PRIMARY KEY AUTOINCREMENT"
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    bool_int = "INTEGER"

    return f"""
    CREATE TABLE IF NOT EXISTS users (
        id TEXT PRIMARY KEY,
        display_name TEXT NOT NULL DEFAULT '',
        email TEXT NOT NULL DEFAULT '',
        avatar_url TEXT NOT NULL DEFAULT '',
        password_hash TEXT NOT NULL DEFAULT '',
        tier TEXT NOT NULL DEFAULT 'FREE',
        license_category TEXT NOT NULL DEFAULT 'Free',
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_users_email ON users(email);

    CREATE TABLE IF NOT EXISTS auth_identities (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        provider TEXT NOT NULL,
        provider_sub TEXT NOT NULL,
        email TEXT NOT NULL DEFAULT '',
        email_verified {bool_int} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL,
        UNIQUE(provider, provider_sub)
    );
    CREATE INDEX IF NOT EXISTS idx_auth_identities_user ON auth_identities(user_id);

    CREATE TABLE IF NOT EXISTS auth_nonces (
        nonce TEXT PRIMARY KEY,
        issued_at {bigint} NOT NULL,
        expires_at {bigint} NOT NULL,
        consumed_at {bigint}
    );
    CREATE INDEX IF NOT EXISTS idx_auth_nonces_expires ON auth_nonces(expires_at);

    CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        device_name TEXT NOT NULL DEFAULT '',
        platform TEXT NOT NULL DEFAULT 'android',
        os_version TEXT NOT NULL DEFAULT '',
        app_version TEXT NOT NULL DEFAULT '',
        last_seen_at {bigint} NOT NULL,
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_devices_user ON devices(user_id, last_seen_at);

    CREATE TABLE IF NOT EXISTS sessions (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
        refresh_token_hash TEXT NOT NULL UNIQUE,
        family_id TEXT NOT NULL,
        expires_at {bigint} NOT NULL,
        revoked_at {bigint},
        created_at {bigint} NOT NULL,
        last_used_at {bigint} NOT NULL,
        ip_hash TEXT NOT NULL DEFAULT ''
    );
    CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id, revoked_at);
    CREATE INDEX IF NOT EXISTS idx_sessions_family ON sessions(family_id);

    CREATE TABLE IF NOT EXISTS user_settings (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        study_days_json TEXT NOT NULL DEFAULT '[1,2,3,4,5]',
        weighted {bool_int} NOT NULL DEFAULT 0,
        subject_mean {bool_int} NOT NULL DEFAULT 0,
        decimals INTEGER NOT NULL DEFAULT 2,
        thresholds_json TEXT NOT NULL DEFAULT '[1.5,2.5,3.5,4.5]',
        theme TEXT NOT NULL DEFAULT 'AMOLED',
        accent INTEGER NOT NULL DEFAULT 0,
        glass INTEGER NOT NULL DEFAULT 70,
        animations {bool_int} NOT NULL DEFAULT 1,
        haptics {bool_int} NOT NULL DEFAULT 1,
        lesson_notice INTEGER NOT NULL DEFAULT 0,
        break_notice INTEGER NOT NULL DEFAULT 0,
        homework_notice {bool_int} NOT NULL DEFAULT 0,
        session_kind TEXT NOT NULL DEFAULT 'LESSONS',
        ai_settings_json TEXT NOT NULL DEFAULT '{{}}',
        extra_config_json TEXT NOT NULL DEFAULT '{{}}',
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL
    );

    CREATE TABLE IF NOT EXISTS subjects (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        name TEXT NOT NULL,
        color INTEGER NOT NULL DEFAULT 0,
        icon TEXT NOT NULL DEFAULT 'book',
        catalog_id TEXT,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_subjects_user ON subjects(user_id, updated_at);

    CREATE TABLE IF NOT EXISTS schedules (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        kind TEXT NOT NULL DEFAULT 'OVERRIDE',
        epoch_day {bigint},
        end_day {bigint},
        day_off {bool_int} NOT NULL DEFAULT 0,
        name TEXT NOT NULL DEFAULT '',
        parent_client_id TEXT,
        meta_json TEXT NOT NULL DEFAULT '{{}}',
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_schedules_user ON schedules(user_id, kind, epoch_day);

    CREATE TABLE IF NOT EXISTS lessons (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        subject_client_id TEXT NOT NULL,
        schedule_client_id TEXT,
        weekday INTEGER NOT NULL,
        position INTEGER NOT NULL,
        room TEXT NOT NULL DEFAULT '',
        teacher TEXT NOT NULL DEFAULT '',
        notes TEXT NOT NULL DEFAULT '',
        start_minute INTEGER,
        end_minute INTEGER,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_lessons_user ON lessons(user_id, weekday, position);

    CREATE TABLE IF NOT EXISTS breaks (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        lesson_client_id TEXT NOT NULL,
        start_minute INTEGER NOT NULL,
        end_minute INTEGER NOT NULL,
        duration_minutes INTEGER NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_breaks_user ON breaks(user_id, lesson_client_id);

    CREATE TABLE IF NOT EXISTS grades (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        subject_client_id TEXT NOT NULL,
        value INTEGER NOT NULL,
        weight DOUBLE PRECISION NOT NULL DEFAULT 1.0,
        type_id TEXT NOT NULL DEFAULT 'answer',
        epoch_day {bigint} NOT NULL,
        comment TEXT NOT NULL DEFAULT '',
        lesson_client_id TEXT,
        created_at {bigint} NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_grades_user_day ON grades(user_id, epoch_day, created_at);

    CREATE TABLE IF NOT EXISTS homework (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        subject_client_id TEXT NOT NULL,
        title TEXT NOT NULL DEFAULT '',
        text TEXT NOT NULL DEFAULT '',
        due_day {bigint} NOT NULL,
        priority TEXT NOT NULL DEFAULT 'NORMAL',
        notes TEXT NOT NULL DEFAULT '',
        done {bool_int} NOT NULL DEFAULT 0,
        status TEXT NOT NULL DEFAULT 'NOT_STARTED',
        archived {bool_int} NOT NULL DEFAULT 0,
        subtasks_json TEXT NOT NULL DEFAULT '[]',
        attachments_json TEXT NOT NULL DEFAULT '[]',
        created_at {bigint} NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_homework_user_due ON homework(user_id, due_day);

    CREATE TABLE IF NOT EXISTS widget_configs (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        scope TEXT NOT NULL,
        widget_kind TEXT,
        name TEXT NOT NULL DEFAULT '',
        favorite {bool_int} NOT NULL DEFAULT 0,
        style_json TEXT NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_widget_configs_user ON widget_configs(user_id, scope);

    CREATE TABLE IF NOT EXISTS chats (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        title TEXT NOT NULL,
        mode TEXT NOT NULL DEFAULT 'CLOUD',
        model_id TEXT NOT NULL DEFAULT 'auto',
        reasoning_level TEXT NOT NULL DEFAULT 'HIGH',
        task_id TEXT,
        cloud_sync_enabled {bool_int} NOT NULL DEFAULT 1,
        created_at {bigint} NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_chats_user ON chats(user_id, updated_at);

    CREATE TABLE IF NOT EXISTS messages (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        chat_client_id TEXT NOT NULL,
        role TEXT NOT NULL,
        content TEXT NOT NULL,
        author_label TEXT NOT NULL DEFAULT '',
        attachments_json TEXT NOT NULL DEFAULT '[]',
        input_tokens INTEGER NOT NULL DEFAULT 0,
        output_tokens INTEGER NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_messages_user_chat ON messages(user_id, chat_client_id, created_at);

    CREATE TABLE IF NOT EXISTS subscriptions (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        tier TEXT NOT NULL DEFAULT 'FREE',
        status TEXT NOT NULL DEFAULT 'ACTIVE',
        provider TEXT NOT NULL DEFAULT 'none',
        provider_subscription_id TEXT,
        activated_at {bigint} NOT NULL,
        expires_at {bigint},
        canceled_at {bigint},
        auto_renew {bool_int} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_subscriptions_user ON subscriptions(user_id, status, updated_at);

    CREATE TABLE IF NOT EXISTS payments (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        subscription_id TEXT REFERENCES subscriptions(id) ON DELETE SET NULL,
        provider TEXT NOT NULL,
        external_payment_id TEXT NOT NULL UNIQUE,
        amount_minor INTEGER NOT NULL DEFAULT 0,
        currency TEXT NOT NULL DEFAULT 'RUB',
        status TEXT NOT NULL,
        tier TEXT NOT NULL,
        verification_json TEXT NOT NULL DEFAULT '{{}}',
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_payments_user ON payments(user_id, created_at);

    CREATE TABLE IF NOT EXISTS entitlements (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        tier TEXT NOT NULL DEFAULT 'FREE',
        license_category TEXT NOT NULL DEFAULT 'Free',
        daily_limit INTEGER NOT NULL DEFAULT 25,
        unlimited_daily {bool_int} NOT NULL DEFAULT 0,
        max_context_tokens INTEGER NOT NULL DEFAULT 24000,
        max_images INTEGER NOT NULL DEFAULT 2,
        chat_history {bool_int} NOT NULL DEFAULT 0,
        experimental_profiles {bool_int} NOT NULL DEFAULT 0,
        all_reasoning_levels {bool_int} NOT NULL DEFAULT 0,
        cloud_import {bool_int} NOT NULL DEFAULT 1,
        source TEXT NOT NULL DEFAULT 'free',
        expires_at {bigint},
        updated_at {bigint} NOT NULL
    );

    CREATE TABLE IF NOT EXISTS subscription_events (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        event_type TEXT NOT NULL,
        from_tier TEXT NOT NULL,
        to_tier TEXT NOT NULL,
        provider TEXT NOT NULL DEFAULT 'system',
        details_json TEXT NOT NULL DEFAULT '{{}}',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_sub_events_user ON subscription_events(user_id, created_at);

    CREATE TABLE IF NOT EXISTS ai_usage (
        id {seq_pk},
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        day_utc TEXT NOT NULL,
        request_id TEXT NOT NULL UNIQUE,
        profile_id TEXT NOT NULL DEFAULT 'auto',
        model_id TEXT NOT NULL DEFAULT 'gemini-3.5-flash-lite',
        reasoning_level TEXT NOT NULL DEFAULT 'high',
        input_tokens INTEGER NOT NULL DEFAULT 0,
        output_tokens INTEGER NOT NULL DEFAULT 0,
        cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_ai_usage_user_day ON ai_usage(user_id, day_utc);

    CREATE TABLE IF NOT EXISTS sync_changes (
        seq {seq_pk},
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        entity_type TEXT NOT NULL,
        entity_client_id TEXT NOT NULL,
        operation TEXT NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        payload_json TEXT NOT NULL DEFAULT '{{}}',
        device_id TEXT NOT NULL DEFAULT '',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_sync_changes_user_seq ON sync_changes(user_id, seq);

    -- Preserved legacy & operational tables (promos, developer keys, budget)
    CREATE TABLE IF NOT EXISTS promo_codes (
        id TEXT PRIMARY KEY,
        salt TEXT NOT NULL,
        code_hash TEXT NOT NULL UNIQUE,
        tier TEXT NOT NULL,
        max_uses INTEGER NOT NULL DEFAULT 1,
        used_count INTEGER NOT NULL DEFAULT 0,
        expires_at {bigint},
        active {bool_int} NOT NULL DEFAULT 1,
        redeemed_by TEXT,
        redeemed_at {bigint},
        created_at {bigint} NOT NULL
    );

    CREATE TABLE IF NOT EXISTS developer_keys (
        id TEXT PRIMARY KEY,
        key_prefix TEXT NOT NULL,
        salt TEXT NOT NULL,
        key_hash TEXT NOT NULL UNIQUE,
        label TEXT NOT NULL DEFAULT '',
        active {bool_int} NOT NULL DEFAULT 1,
        revoked {bool_int} NOT NULL DEFAULT 0,
        revoked_at {bigint},
        revoked_reason TEXT,
        expires_at {bigint},
        max_activations INTEGER NOT NULL DEFAULT 1,
        activation_count INTEGER NOT NULL DEFAULT 0,
        activated_by_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
        activated_device_id TEXT,
        activated_at {bigint},
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_developer_keys_user ON developer_keys(activated_by_user_id);

    CREATE TABLE IF NOT EXISTS dev_key_attempts (
        id {seq_pk},
        actor_key TEXT NOT NULL,
        attempted_at {bigint} NOT NULL,
        success {bool_int} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_dev_key_attempts_actor ON dev_key_attempts(actor_key, attempted_at);

    CREATE TABLE IF NOT EXISTS dev_key_idempotency (
        request_id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        response_json TEXT NOT NULL,
        created_at {bigint} NOT NULL
    );

    CREATE TABLE IF NOT EXISTS budget_usage (
        period_key TEXT PRIMARY KEY,
        spent_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0
    );

    CREATE TABLE IF NOT EXISTS legacy_idempotency_keys (
        request_id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        response_json TEXT NOT NULL,
        created_at {bigint} NOT NULL
    );
    """


def _migration_2_sql(dialect: str) -> str:
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    bool_int = "SMALLINT" if dialect == "postgresql" else "INTEGER"
    return f"""
    CREATE TABLE IF NOT EXISTS password_credentials (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        login_key TEXT NOT NULL UNIQUE,
        password_salt TEXT NOT NULL,
        password_hash TEXT NOT NULL,
        iterations INTEGER NOT NULL DEFAULT 260000,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE UNIQUE INDEX IF NOT EXISTS idx_password_credentials_login ON password_credentials(login_key);

    CREATE TABLE IF NOT EXISTS diary_accounts (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        provider_id TEXT NOT NULL,
        external_student_id TEXT NOT NULL,
        display_name TEXT NOT NULL DEFAULT '',
        class_name TEXT NOT NULL DEFAULT '',
        school_name TEXT NOT NULL DEFAULT '',
        region_label TEXT NOT NULL DEFAULT '',
        is_synthetic_demo {bool_int} NOT NULL DEFAULT 0,
        last_synced_at {bigint} NOT NULL DEFAULT 0,
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_diary_accounts_user ON diary_accounts(user_id, provider_id);

    CREATE TABLE IF NOT EXISTS attendance_records (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        diary_account_client_id TEXT NOT NULL,
        epoch_day {bigint} NOT NULL,
        subject_client_id TEXT,
        subject_name TEXT NOT NULL DEFAULT '',
        lesson_number INTEGER,
        status TEXT NOT NULL,
        arrival_time TEXT NOT NULL DEFAULT '',
        departure_time TEXT NOT NULL DEFAULT '',
        reason TEXT NOT NULL DEFAULT '',
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_attendance_user_day ON attendance_records(user_id, epoch_day);

    CREATE TABLE IF NOT EXISTS period_final_grades (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        diary_account_client_id TEXT NOT NULL,
        subject_client_id TEXT NOT NULL,
        subject_name TEXT NOT NULL DEFAULT '',
        period_name TEXT NOT NULL,
        period_kind TEXT NOT NULL,
        grade_value INTEGER,
        weighted_average DOUBLE PRECISION,
        start_epoch_day {bigint},
        end_epoch_day {bigint},
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_period_final_user_subject ON period_final_grades(user_id, subject_client_id);

    CREATE TABLE IF NOT EXISTS study_materials (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_id TEXT NOT NULL,
        diary_account_client_id TEXT NOT NULL,
        subject_client_id TEXT,
        subject_name TEXT NOT NULL DEFAULT '',
        homework_client_id TEXT,
        title TEXT NOT NULL,
        material_type TEXT NOT NULL,
        url TEXT NOT NULL DEFAULT '',
        status TEXT NOT NULL DEFAULT '',
        due_epoch_day {bigint},
        version INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL,
        deleted_at {bigint},
        UNIQUE(user_id, client_id)
    );
    CREATE INDEX IF NOT EXISTS idx_study_materials_user_due ON study_materials(user_id, due_epoch_day);
    """


def _migration_3_sql(dialect: str) -> str:
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    return f"""
    CREATE TABLE IF NOT EXISTS ai_operation_reservations (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        request_id TEXT NOT NULL,
        fingerprint TEXT NOT NULL,
        day_utc TEXT NOT NULL,
        expires_at {bigint} NOT NULL,
        committed INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (user_id, request_id)
    );
    CREATE INDEX IF NOT EXISTS idx_ai_reservations_day
        ON ai_operation_reservations(user_id, day_utc, committed, expires_at);
    """


def _migration_4_sql(dialect: str) -> str:
    """
    Migration 4: Skull Flow 1.9 Beta — Account 1.0, Friends, Messenger 1.0,
    Media Metadata, Shared Schedule & Homework, Privacy Center, Push Tokens,
    Moderation Reports, and Security Audit Logs.
    Strictly additive — preserves 100% of v1.8 tables and keeps personal messenger
    completely isolated from AI chats/messages.
    """
    seq_pk = "BIGSERIAL PRIMARY KEY" if dialect == "postgresql" else "INTEGER PRIMARY KEY AUTOINCREMENT"
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    bool_int = "SMALLINT" if dialect == "postgresql" else "INTEGER"

    return f"""
    -- Skull Flow Account 1.0 credentials (Argon2id / scrypt with brute-force lockout)
    CREATE TABLE IF NOT EXISTS user_credentials (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        algo TEXT NOT NULL,
        params_json TEXT NOT NULL DEFAULT '{{}}',
        salt_hex TEXT NOT NULL,
        password_hash TEXT NOT NULL,
        failed_attempts INTEGER NOT NULL DEFAULT 0,
        locked_until {bigint} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );

    -- Public & private profile metadata (UUID user_id is immutable PK; username is mutable unique handle)
    CREATE TABLE IF NOT EXISTS user_profiles (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        username TEXT UNIQUE,
        bio TEXT NOT NULL DEFAULT '',
        avatar_media_id TEXT,
        recovery_email TEXT NOT NULL DEFAULT '',
        recovery_email_verified {bool_int} NOT NULL DEFAULT 0,
        timezone_id TEXT NOT NULL DEFAULT 'UTC',
        searchable_by_username {bool_int} NOT NULL DEFAULT 1,
        allow_friend_requests {bool_int} NOT NULL DEFAULT 1,
        username_changed_at {bigint},
        last_active_at {bigint} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE UNIQUE INDEX IF NOT EXISTS idx_user_profiles_username ON user_profiles(username);

    -- Password recovery tokens (salted SHA-256 hash only)
    CREATE TABLE IF NOT EXISTS password_reset_tokens (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        code_hash TEXT NOT NULL,
        delivery_email TEXT NOT NULL DEFAULT '',
        expires_at {bigint} NOT NULL,
        consumed_at {bigint},
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_pw_reset_user ON password_reset_tokens(user_id, expires_at);

    -- Friends & Blocking
    CREATE TABLE IF NOT EXISTS friend_requests (
        id TEXT PRIMARY KEY,
        from_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        to_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        status TEXT NOT NULL DEFAULT 'PENDING',
        message TEXT NOT NULL DEFAULT '',
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_friend_requests_to ON friend_requests(to_user_id, status, updated_at);
    CREATE INDEX IF NOT EXISTS idx_friend_requests_from ON friend_requests(from_user_id, status, updated_at);
    CREATE INDEX IF NOT EXISTS idx_friend_requests_pair ON friend_requests(from_user_id, to_user_id, status);

    CREATE TABLE IF NOT EXISTS friendships (
        user_low_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        user_high_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        created_at {bigint} NOT NULL,
        PRIMARY KEY (user_low_id, user_high_id)
    );
    CREATE INDEX IF NOT EXISTS idx_friendships_low ON friendships(user_low_id);
    CREATE INDEX IF NOT EXISTS idx_friendships_high ON friendships(user_high_id);

    CREATE TABLE IF NOT EXISTS blocked_users (
        blocker_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        blocked_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        reason TEXT NOT NULL DEFAULT '',
        created_at {bigint} NOT NULL,
        PRIMARY KEY (blocker_user_id, blocked_user_id)
    );
    CREATE INDEX IF NOT EXISTS idx_blocked_users_blocked ON blocked_users(blocked_user_id);

    -- Private media storage metadata (binary payloads live in protected filesystem storage outside SQL)
    CREATE TABLE IF NOT EXISTS media_files (
        id TEXT PRIMARY KEY,
        owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        scope TEXT NOT NULL DEFAULT 'MESSAGE',
        conversation_id TEXT,
        media_kind TEXT NOT NULL,
        mime_type TEXT NOT NULL,
        file_size {bigint} NOT NULL DEFAULT 0,
        duration_ms INTEGER NOT NULL DEFAULT 0,
        width INTEGER NOT NULL DEFAULT 0,
        height INTEGER NOT NULL DEFAULT 0,
        waveform_json TEXT NOT NULL DEFAULT '[]',
        storage_rel_path TEXT NOT NULL,
        thumb_rel_path TEXT,
        sha256 TEXT NOT NULL DEFAULT '',
        attached {bool_int} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_media_files_owner ON media_files(owner_user_id, created_at);
    CREATE INDEX IF NOT EXISTS idx_media_files_conv ON media_files(conversation_id);
    CREATE INDEX IF NOT EXISTS idx_media_files_orphan ON media_files(attached, created_at);

    -- Skull Flow Messenger 1.0 (strictly separate from AI chats/messages)
    CREATE TABLE IF NOT EXISTS social_conversations (
        id TEXT PRIMARY KEY,
        kind TEXT NOT NULL DEFAULT 'DIRECT',
        pair_key TEXT UNIQUE,
        last_message_id TEXT,
        last_message_preview TEXT NOT NULL DEFAULT '',
        last_message_type TEXT NOT NULL DEFAULT '',
        last_message_at {bigint} NOT NULL DEFAULT 0,
        created_at {bigint} NOT NULL,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_social_conv_updated ON social_conversations(last_message_at);

    CREATE TABLE IF NOT EXISTS social_conversation_members (
        conversation_id TEXT NOT NULL REFERENCES social_conversations(id) ON DELETE CASCADE,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        pinned {bool_int} NOT NULL DEFAULT 0,
        muted {bool_int} NOT NULL DEFAULT 0,
        muted_until {bigint},
        last_read_seq {bigint} NOT NULL DEFAULT 0,
        last_delivered_seq {bigint} NOT NULL DEFAULT 0,
        joined_at {bigint} NOT NULL,
        PRIMARY KEY (conversation_id, user_id)
    );
    CREATE INDEX IF NOT EXISTS idx_social_members_user ON social_conversation_members(user_id, pinned);

    CREATE TABLE IF NOT EXISTS social_messages (
        seq {seq_pk},
        id TEXT NOT NULL UNIQUE,
        conversation_id TEXT NOT NULL REFERENCES social_conversations(id) ON DELETE CASCADE,
        sender_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        client_message_id TEXT NOT NULL,
        message_type TEXT NOT NULL DEFAULT 'TEXT',
        body_text TEXT NOT NULL DEFAULT '',
        payload_json TEXT NOT NULL DEFAULT '{{}}',
        reply_to_message_id TEXT,
        edited_at {bigint},
        deleted_at {bigint},
        created_at {bigint} NOT NULL,
        UNIQUE(conversation_id, sender_user_id, client_message_id)
    );
    CREATE INDEX IF NOT EXISTS idx_social_messages_conv_seq ON social_messages(conversation_id, seq);
    CREATE INDEX IF NOT EXISTS idx_social_messages_sender ON social_messages(sender_user_id, created_at);

    CREATE TABLE IF NOT EXISTS social_message_attachments (
        id TEXT PRIMARY KEY,
        message_id TEXT NOT NULL REFERENCES social_messages(id) ON DELETE CASCADE,
        media_id TEXT NOT NULL REFERENCES media_files(id) ON DELETE CASCADE,
        position INTEGER NOT NULL DEFAULT 0,
        caption TEXT NOT NULL DEFAULT ''
    );
    CREATE INDEX IF NOT EXISTS idx_social_msg_att_msg ON social_message_attachments(message_id, position);
    CREATE INDEX IF NOT EXISTS idx_social_msg_att_media ON social_message_attachments(media_id);

    CREATE TABLE IF NOT EXISTS social_message_receipts (
        message_id TEXT NOT NULL REFERENCES social_messages(id) ON DELETE CASCADE,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        status TEXT NOT NULL DEFAULT 'DELIVERED',
        updated_at {bigint} NOT NULL,
        PRIMARY KEY (message_id, user_id)
    );
    CREATE INDEX IF NOT EXISTS idx_social_receipts_msg ON social_message_receipts(message_id);

    -- Authoritative per-user realtime event stream for reconnect catch-up without duplicates
    CREATE TABLE IF NOT EXISTS social_events (
        seq {seq_pk},
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        event_type TEXT NOT NULL,
        payload_json TEXT NOT NULL DEFAULT '{{}}',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_social_events_user_seq ON social_events(user_id, seq);

    -- Skull Flow Privacy Center (ALL academic defaults strictly NOBODY for minor safety)
    CREATE TABLE IF NOT EXISTS privacy_settings (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        avatar_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS',
        display_name_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS',
        study_status_vis TEXT NOT NULL DEFAULT 'NOBODY',
        current_subject_vis TEXT NOT NULL DEFAULT 'NOBODY',
        lesson_end_time_vis TEXT NOT NULL DEFAULT 'NOBODY',
        break_end_time_vis TEXT NOT NULL DEFAULT 'NOBODY',
        day_schedule_vis TEXT NOT NULL DEFAULT 'NOBODY',
        week_schedule_vis TEXT NOT NULL DEFAULT 'NOBODY',
        homework_vis TEXT NOT NULL DEFAULT 'NOBODY',
        homework_status_vis TEXT NOT NULL DEFAULT 'NOBODY',
        online_status_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS',
        typing_indicator_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS',
        read_receipts_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS',
        updated_at {bigint} NOT NULL
    );

    -- Per-friend granular sharing permissions (NULL=inherit, 1=allow, 0=deny)
    CREATE TABLE IF NOT EXISTS sharing_permissions (
        owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        friend_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        allow_study_status {bool_int},
        allow_current_subject {bool_int},
        allow_lesson_end_time {bool_int},
        allow_break_end_time {bool_int},
        allow_day_schedule {bool_int},
        allow_week_schedule {bool_int},
        allow_homework {bool_int},
        allow_homework_status {bool_int},
        allow_common_breaks {bool_int},
        updated_at {bigint} NOT NULL,
        PRIMARY KEY (owner_user_id, friend_user_id)
    );
    CREATE INDEX IF NOT EXISTS idx_sharing_perms_friend ON sharing_permissions(friend_user_id);

    -- Voluntary academic snapshot used for friend study status, shared schedule, common breaks & homework
    -- NEVER stores grades or external auth tokens!
    CREATE TABLE IF NOT EXISTS shared_academic_snapshots (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        timezone_id TEXT NOT NULL DEFAULT 'UTC',
        study_days_json TEXT NOT NULL DEFAULT '[1,2,3,4,5]',
        subjects_json TEXT NOT NULL DEFAULT '[]',
        lessons_json TEXT NOT NULL DEFAULT '[]',
        overrides_json TEXT NOT NULL DEFAULT '[]',
        holidays_json TEXT NOT NULL DEFAULT '[]',
        homework_json TEXT NOT NULL DEFAULT '[]',
        updated_at {bigint} NOT NULL
    );

    -- Push notification tokens & privacy settings
    CREATE TABLE IF NOT EXISTS push_tokens (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        device_id TEXT NOT NULL,
        provider TEXT NOT NULL DEFAULT 'fcm',
        token TEXT NOT NULL,
        hide_lockscreen_preview {bool_int} NOT NULL DEFAULT 1,
        muted_global {bool_int} NOT NULL DEFAULT 0,
        updated_at {bigint} NOT NULL,
        UNIQUE(user_id, device_id)
    );
    CREATE INDEX IF NOT EXISTS idx_push_tokens_user ON push_tokens(user_id);

    -- Moderation reports & Security audit logs (never logs passwords, tokens, or chat text)
    CREATE TABLE IF NOT EXISTS reports (
        id TEXT PRIMARY KEY,
        reporter_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        target_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        message_id TEXT,
        category TEXT NOT NULL,
        details TEXT NOT NULL DEFAULT '',
        status TEXT NOT NULL DEFAULT 'OPEN',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_reports_reporter ON reports(reporter_user_id, created_at);
    CREATE INDEX IF NOT EXISTS idx_reports_target ON reports(target_user_id, created_at);

    CREATE TABLE IF NOT EXISTS audit_logs (
        id {seq_pk},
        user_id TEXT,
        actor_ip_hash TEXT NOT NULL DEFAULT '',
        event_type TEXT NOT NULL,
        outcome TEXT NOT NULL DEFAULT 'OK',
        meta_json TEXT NOT NULL DEFAULT '{{}}',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_audit_logs_user ON audit_logs(user_id, created_at);
    CREATE INDEX IF NOT EXISTS idx_audit_logs_type ON audit_logs(event_type, created_at);
    """


def _migration_5_sql(dialect: str) -> str:
    """
    Migration v5 — Skull Flow 1.9.1 Alpha:
    - `privacy_field_friends`: exact per-field friend allow-list for SELECTED_FRIENDS across all 13 privacy controls.
    - `test_accounts`: strict DB-level isolation tag for Developer Edition test accounts (Development env only).
    """
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    return f"""
    CREATE TABLE IF NOT EXISTS privacy_field_friends (
        owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        field_key TEXT NOT NULL,
        friend_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        created_at {bigint} NOT NULL,
        PRIMARY KEY (owner_user_id, field_key, friend_user_id)
    );
    CREATE INDEX IF NOT EXISTS idx_priv_field_friends_owner ON privacy_field_friends(owner_user_id, field_key);
    CREATE INDEX IF NOT EXISTS idx_priv_field_friends_friend ON privacy_field_friends(friend_user_id);

    CREATE TABLE IF NOT EXISTS test_accounts (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        created_by_dev_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        label TEXT NOT NULL DEFAULT '',
        created_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_test_accounts_dev ON test_accounts(created_by_dev_id, created_at);
    """


def _migration_6_sql(dialect: str) -> str:
    """
    Migration v6 — Skull Flow 1.9.3 Alpha:
    - Per-member `cleared_before_seq` and `hidden_before_seq` on `social_conversation_members`
      enabling real per-user Clear Chat History and Delete Conversation without harming the peer.
    """
    if dialect == "postgresql":
        return """
        ALTER TABLE social_conversation_members ADD COLUMN IF NOT EXISTS cleared_before_seq BIGINT NOT NULL DEFAULT 0;
        ALTER TABLE social_conversation_members ADD COLUMN IF NOT EXISTS hidden_before_seq BIGINT NOT NULL DEFAULT 0;
        """
    return """
    ALTER TABLE social_conversation_members ADD COLUMN cleared_before_seq INTEGER NOT NULL DEFAULT 0;
    ALTER TABLE social_conversation_members ADD COLUMN hidden_before_seq INTEGER NOT NULL DEFAULT 0;
    """


def _migration_7_sql(dialect: str) -> str:
    millis = "BIGINT" if dialect == "postgresql" else "INTEGER"
    seq = "BIGSERIAL PRIMARY KEY" if dialect == "postgresql" else "INTEGER PRIMARY KEY AUTOINCREMENT"
    return f"""
    ALTER TABLE privacy_settings ADD COLUMN calls_vis TEXT NOT NULL DEFAULT 'ALL_FRIENDS';
    ALTER TABLE privacy_settings ADD COLUMN calls_relay_only INTEGER NOT NULL DEFAULT 1;
    CREATE TABLE voice_call_lock (id INTEGER PRIMARY KEY);
    INSERT INTO voice_call_lock(id) VALUES (1);
    CREATE TABLE voice_calls (
        id TEXT PRIMARY KEY,
        request_id TEXT NOT NULL,
        conversation_id TEXT NOT NULL REFERENCES social_conversations(id) ON DELETE CASCADE,
        caller_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        callee_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        caller_session TEXT NOT NULL,
        callee_session TEXT,
        state TEXT NOT NULL,
        relay_only INTEGER NOT NULL,
        caller_ready INTEGER NOT NULL DEFAULT 0,
        callee_ready INTEGER NOT NULL DEFAULT 0,
        created_at {millis} NOT NULL,
        caller_seen {millis} NOT NULL,
        callee_seen {millis},
        connected_at {millis},
        ended_at {millis},
        expires_at {millis} NOT NULL,
        UNIQUE(caller_session, request_id)
    );
    CREATE INDEX idx_voice_calls_caller ON voice_calls(caller_id, ended_at, created_at);
    CREATE INDEX idx_voice_calls_callee ON voice_calls(callee_id, ended_at);
    CREATE TABLE voice_call_signals (
        seq {seq},
        call_id TEXT NOT NULL REFERENCES voice_calls(id) ON DELETE CASCADE,
        recipient_id TEXT NOT NULL,
        signal_id TEXT NOT NULL,
        payload_json TEXT NOT NULL,
        UNIQUE(call_id, recipient_id, signal_id)
    );
    CREATE INDEX idx_voice_call_signals_recipient ON voice_call_signals(call_id, recipient_id, seq);
    """


def _migration_8_sql(dialect: str) -> str:
    return """
    ALTER TABLE sync_changes ADD COLUMN mutation_id TEXT;
    CREATE UNIQUE INDEX idx_sync_changes_mutation ON sync_changes(user_id, device_id, mutation_id)
        WHERE mutation_id IS NOT NULL;
    """


def _migration_9_sql(dialect: str) -> str:
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    real_t = "DOUBLE PRECISION" if dialect == "postgresql" else "REAL"
    return f"""
    CREATE TABLE IF NOT EXISTS class_rating_opt_in (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        class_scope_hash TEXT NOT NULL,
        enabled INTEGER NOT NULL DEFAULT 0,
        display_name TEXT NOT NULL DEFAULT '',
        avatar_url TEXT NOT NULL DEFAULT '',
        updated_at {bigint} NOT NULL
    );
    CREATE TABLE IF NOT EXISTS class_rating_entries (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        class_scope_hash TEXT NOT NULL,
        subject_key TEXT NOT NULL,
        period_key TEXT NOT NULL,
        rank_place INTEGER NOT NULL DEFAULT 0,
        average_mark {real_t} NOT NULL DEFAULT 0.0,
        rank_status TEXT NOT NULL DEFAULT 'stable',
        updated_at {bigint} NOT NULL,
        PRIMARY KEY (user_id, class_scope_hash, subject_key, period_key)
    );
    CREATE INDEX IF NOT EXISTS idx_class_rating_scope ON class_rating_entries(class_scope_hash, subject_key, period_key);
    """


def _migration_10_sql(dialect: str) -> str:
    bigint = "BIGINT" if dialect == "postgresql" else "INTEGER"
    return f"""
    CREATE TABLE IF NOT EXISTS class_rating_hidden_slots (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        class_scope_hash TEXT NOT NULL,
        hidden_slot_hash TEXT NOT NULL,
        enabled INTEGER NOT NULL DEFAULT 1,
        updated_at {bigint} NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_class_rating_hidden_scope
        ON class_rating_hidden_slots(class_scope_hash, enabled);
    """


MIGRATIONS: list[tuple[int, str, Any]] = [
    (1, "v18_normalized_relational_schema", _migration_1_sql),
    (2, "v18_diary_and_password_auth", _migration_2_sql),
    (3, "v18_shared_ai_operation_reservations", _migration_3_sql),
    (4, "v19_account_social_messenger_privacy_schema", _migration_4_sql),
    (5, "v191_selected_friends_privacy_and_dev_test_accounts", _migration_5_sql),
    (6, "v193_conversation_clear_and_hide", _migration_6_sql),
    (7, "v20_voice_calls", _migration_7_sql),
    (8, "v201_sync_mutation_receipts", _migration_8_sql),
    (9, "v240_opt_in_class_rating", _migration_9_sql),
    (10, "v262_class_rating_hidden_slots", _migration_10_sql),
]


class DatabaseService:
    """Thread-safe Database Service for PostgreSQL 18 (prod) & SQLite WAL (tests)."""

    def __init__(self, database_url: str = "", sqlite_path: Path | None = None) -> None:
        self.database_url = database_url.strip()
        self.sqlite_path = sqlite_path
        self.dialect = "postgresql" if self.database_url.startswith(("postgres://", "postgresql://")) else "sqlite"
        if self.dialect == "postgresql" and psycopg is None:
            raise RuntimeError("SCHOOLFLOW_DATABASE_URL requires python3-psycopg installed.")
        self._lock = threading.RLock()
        self._init_schema()

    def _open_raw(self) -> Any:
        if self.dialect == "postgresql":
            return psycopg.connect(self.database_url, autocommit=False)
        assert self.sqlite_path is not None
        self.sqlite_path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(str(self.sqlite_path), timeout=30.0, isolation_level=None)
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.execute("PRAGMA busy_timeout=10000")
        return conn

    @contextlib.contextmanager
    def transaction(self) -> Iterator[DbConnection]:
        if self.dialect == "sqlite":
            with self._lock:
                raw = self._open_raw()
                conn = DbConnection(raw, "sqlite")
                try:
                    raw.execute("BEGIN IMMEDIATE")
                    yield conn
                    raw.execute("COMMIT")
                except Exception:
                    try:
                        raw.execute("ROLLBACK")
                    except Exception:
                        pass
                    raise
                finally:
                    raw.close()
        else:
            raw = self._open_raw()
            conn = DbConnection(raw, "postgresql")
            try:
                yield conn
                raw.commit()
            except Exception:
                try:
                    raw.rollback()
                except Exception:
                    pass
                raise
            finally:
                raw.close()

    @contextlib.contextmanager
    def read(self) -> Iterator[DbConnection]:
        if self.dialect == "sqlite":
            with self._lock:
                raw = self._open_raw()
                try:
                    yield DbConnection(raw, "sqlite")
                finally:
                    raw.close()
        else:
            raw = self._open_raw()
            try:
                yield DbConnection(raw, "postgresql")
            finally:
                raw.close()

    def _init_schema(self) -> None:
        with self.transaction() as conn:
            bigint = "BIGINT" if self.dialect == "postgresql" else "INTEGER"
            conn.execute(
                f"""
                CREATE TABLE IF NOT EXISTS schema_migrations (
                    version INTEGER PRIMARY KEY,
                    name TEXT NOT NULL,
                    applied_at {bigint} NOT NULL
                )
                """
            )
            applied = {int(r["version"]) for r in conn.fetchall("SELECT version FROM schema_migrations")}
            now_ms = int(time.time() * 1000)
            for version, name, builder in MIGRATIONS:
                if version not in applied:
                    conn.executescript(builder(self.dialect))
                    conn.execute(
                        "INSERT INTO schema_migrations(version, name, applied_at) VALUES (?, ?, ?)",
                        (version, name, now_ms),
                    )

    def schema_version(self) -> int:
        with self.read() as conn:
            row = conn.fetchone("SELECT MAX(version) AS v FROM schema_migrations")
            return int(row["v"]) if row and row["v"] is not None else 0
