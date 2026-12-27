#!/usr/bin/env bash
set -euo pipefail

# Unified Skull Flow backend release builder, deployer, verifier, and rollback script.
# Preserves backward compatibility with legacy deploy_v19.sh invocations while enforcing:
#   - local syntax check + full backend unit tests before packaging
#   - reproducible release tarball + SHA-256 manifest (never includes secrets, DBs, or media)
#   - pre-deploy DB/config/code backups in /var/backups/schoolflow/releases/<timestamp>/
#   - zero modification to unrelated nginx virtual hosts (e.g. other-service.example.com)
#   - automatic code rollback if restart, health-check, version check, or live E2E fails
#
# Usage:
#   ./server/deploy/deploy_v19.sh --build-only
#   ./server/deploy/deploy_v19.sh --check-config
#   VPS_HOST=your-vps.example.com VPS_USER=root PUBLIC_API_URL=https://api.example.com ./server/deploy/deploy_v19.sh
#   VPS_HOST=your-vps.example.com VPS_USER=root ./server/deploy/deploy_v19.sh --rollback /var/backups/schoolflow/releases/<ts>

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$SERVER_DIR/.." && pwd)"
OUT_DIR="${OUT_DIR:-$REPO_ROOT/qa/server-releases}"

MODE="deploy"
ROLLBACK_DIR=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --build-only) MODE="build"; shift ;;
    --check-config) MODE="check"; shift ;;
    --rollback) MODE="rollback"; ROLLBACK_DIR="${2:-}"; shift 2 ;;
    --skip-tests) SKIP_TESTS=1; shift ;;
    --skip-social) VERIFY_SKIP_SOCIAL=1; shift ;;
    -h|--help)
      grep '^#' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *) echo "Unknown flag: $1" >&2; exit 2 ;;
  esac
done

SERVER_VERSION="$(python3 -c 'import re,pathlib; t=pathlib.Path(pathlib.sys.argv[1]).read_text("utf-8"); m=re.search(r"^SERVER_VERSION\s*=\s*\"([^\"]+)\"", t, re.M); print(m.group(1) if m else "unknown")' "$SERVER_DIR/schoolflow_server.py")"
MIN_SCHEMA="${MIN_SCHEMA:-9}"
TS="$(date -u +%Y%m%d_%H%M%S)"

VPS_HOST="${VPS_HOST:-your-vps.example.com}"
VPS_USER="${VPS_USER:-root}"
SSH_PORT="${SSH_PORT:-22}"
SSH_COMMON_OPTS=(-o StrictHostKeyChecking=yes -o ConnectTimeout=10)
if [[ -n "${SSH_KEY:-}" ]]; then
  SSH_COMMON_OPTS+=(-i "$SSH_KEY")
fi
if [[ -n "${SSH_CONTROL_PATH:-}" ]]; then
  SSH_COMMON_OPTS+=(-o "ControlPath=$SSH_CONTROL_PATH")
fi
if [[ "${SSH_BATCH_MODE:-0}" == "1" ]]; then
  SSH_COMMON_OPTS+=(-o BatchMode=yes)
fi
SSH_OPTS=(-p "$SSH_PORT" "${SSH_COMMON_OPTS[@]}")
SCP_OPTS=(-P "$SSH_PORT" "${SSH_COMMON_OPTS[@]}")

build_and_test_release() {
  echo "==> [1/4] Checking Python syntax..."
  python3 -m py_compile "$SERVER_DIR/schoolflow_server.py" "$SERVER_DIR/skullflow_server.py" \
    "$SCRIPT_DIR/verify_live_v19.py" "$SERVER_DIR"/sf_backend/*.py

  if [[ "${SKIP_TESTS:-0}" != "1" ]]; then
    echo "==> [2/4] Running backend unit tests..."
    (cd "$REPO_ROOT" && python3 -B -m unittest discover -s server)
  else
    echo "==> [2/4] SKIP_TESTS=1 (skipping unit tests)"
  fi

  echo "==> [3/4] Packaging release tarball for ${SERVER_VERSION}..."
  mkdir -p "$OUT_DIR"
  TARBALL="${OUT_DIR}/schoolflow-server-${SERVER_VERSION}.tar.gz"
  SHA_FILE="${TARBALL}.sha256"
  tar -C "$SERVER_DIR" \
    --exclude='__pycache__' \
    --exclude='*.pyc' \
    --exclude='.env' \
    --exclude='*.env' \
    --exclude='*.db' \
    --exclude='*.db-*' \
    --exclude='*.pem' \
    --exclude='*.key' \
    --exclude='media_storage' \
    -czf "$TARBALL" \
    schoolflow_server.py skullflow_server.py sf_backend deploy README.md admin_dev_keys.py admin_promos.py Dockerfile .env.example

  # Guard: fail immediately if any secret file leaked into the release archive.
  if tar -tzf "$TARBALL" | grep -E '(^|/)\.env$|(\.pem|\.key|\.db)$' >/dev/null; then
    echo "ERROR: Secret/DB file detected in release archive!" >&2
    rm -f "$TARBALL"
    exit 1
  fi
  (cd "$OUT_DIR" && sha256sum "$(basename "$TARBALL")") > "$SHA_FILE"
  echo "    Archive: $TARBALL ($(stat -c%s "$TARBALL") bytes)"
  echo "    SHA-256: $(cat "$SHA_FILE")"
}

if [[ "$MODE" == "build" ]]; then
  build_and_test_release
  echo "==> [4/4] Build-only complete for Skull Flow backend ${SERVER_VERSION}."
  exit 0
fi

if [[ "$MODE" == "check" ]]; then
  echo "==> Local template & secret check for Skull Flow backend ${SERVER_VERSION}..."
  python3 -m py_compile "$SERVER_DIR/schoolflow_server.py" "$SCRIPT_DIR/verify_live_v19.py" "$SERVER_DIR"/sf_backend/*.py
  for req_file in "$SERVER_DIR/.env.example" "$SCRIPT_DIR/nginx-schoolflow-https.conf" "$SCRIPT_DIR/backup_pg.sh" "$SCRIPT_DIR/restore_pg.sh"; do
    [[ -f "$req_file" ]] || { echo "MISSING: $req_file" >&2; exit 1; }
  done
  if grep -rnE "AIza[0-9A-Za-z_-]{30,}" "$SERVER_DIR" --exclude-dir=__pycache__ >/dev/null 2>&1; then
    echo "ERROR: Possible hardcoded Google API key found in server/!" >&2
    exit 1
  fi
  echo "[OK] Local configuration & secret hygiene passed."
  exit 0
fi

if [[ "$MODE" == "rollback" ]]; then
  [[ -n "$ROLLBACK_DIR" ]] || { echo "Usage: $0 --rollback /var/backups/schoolflow/releases/<ts>" >&2; exit 2; }
  echo "==> Rolling back remote backend from ${ROLLBACK_DIR}..."
  ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "
    set -euo pipefail
    [[ -f '${ROLLBACK_DIR}/prev_code.tar.gz' ]] || { echo 'Missing prev_code.tar.gz' >&2; exit 1; }
    META='${ROLLBACK_DIR}/release.meta'
    SVC=\$(awk -F= '/^SERVICE_NAME=/{print \$2}' \"\$META\")
    WDIR=\$(awk -F= '/^REMOTE_DIR=/{print \$2}' \"\$META\")
    [[ -n \"\$WDIR\" ]] || { echo 'Missing REMOTE_DIR in release.meta' >&2; exit 1; }
    tar -C \"\$WDIR\" -xzf '${ROLLBACK_DIR}/prev_code.tar.gz'
    if [[ -n \"\$SVC\" ]]; then
      systemctl restart \"\$SVC\"
      sleep 2
      systemctl is-active \"\$SVC\"
    fi
    echo 'Rollback code restored. If a DB migration failed, restore PG dump manually from ${ROLLBACK_DIR}/.'
  "
  exit 0
fi

# Full safe deploy flow
build_and_test_release

echo "==> [4/4] Starting safe VPS deployment of ${SERVER_VERSION} to ${VPS_USER}@${VPS_HOST}:${SSH_PORT}..."
ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "echo 'SSH OK on' \$(hostname)"

DETECTED=$(ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" '
  SVC=$(systemctl list-units --type=service --all --no-legend | awk "/schoolflow|skullflow/ {print \$1; exit}")
  WDIR=""
  if [[ -n "$SVC" ]]; then
    WDIR=$(systemctl show -p WorkingDirectory --value "$SVC" 2>/dev/null || true)
    if [[ -z "$WDIR" ]]; then
      EXEC=$(systemctl show -p ExecStart --value "$SVC" 2>/dev/null || true)
      WDIR=$(echo "$EXEC" | grep -oE "/[^ ]+schoolflow_server\.py" | head -n1 | xargs -r dirname || true)
    fi
  fi
  if [[ -z "$WDIR" ]]; then
    PID=$(pgrep -f "schoolflow_server\.py" | head -n1 || true)
    if [[ -n "$PID" ]]; then
      WDIR=$(readlink -f "/proc/$PID/cwd" 2>/dev/null || true)
    fi
  fi
  echo "SVC=${SVC}"
  echo "WDIR=${WDIR}"
  echo "NGINX_SITES=$(ls /etc/nginx/sites-enabled 2>/dev/null | tr "\n" " " || true)"
')
echo "$DETECTED"
SERVICE_NAME="${SERVICE_NAME:-$(echo "$DETECTED" | awk -F= '/^SVC=/{print $2}')}"
REMOTE_DIR="${REMOTE_DIR:-$(echo "$DETECTED" | awk -F= '/^WDIR=/{print $2}')}"
[[ "$SERVICE_NAME" =~ ^(schoolflow|skullflow)[a-zA-Z0-9._@-]*\.service$ ]] || {
  echo "ERROR: Expected a Skull Flow systemd service." >&2
  exit 1
}
[[ "$REMOTE_DIR" =~ ^/[a-zA-Z0-9/._-]+$ && "$REMOTE_DIR" != *..* ]] || {
  echo "ERROR: Could not determine a safe service directory. Pass REMOTE_DIR=..." >&2
  exit 1
}

RELEASE_BACKUP_DIR="/var/backups/schoolflow/releases/${TS}_${SERVER_VERSION}_${SERVICE_NAME}"
VERIFY_URL="${PUBLIC_API_URL:-http://${VPS_HOST}:${REMOTE_PORT:-8787}}"
DEPLOY_SUCCEEDED=0
INSTALL_STARTED=0

rollback_remote() {
  if [[ "$DEPLOY_SUCCEEDED" == "1" || "$INSTALL_STARTED" != "1" ]]; then return; fi
  echo "!!! Deployment failed. Restoring code from ${RELEASE_BACKUP_DIR}..." >&2
  if ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "
    set -euo pipefail
    test -s '${RELEASE_BACKUP_DIR}/prev_code.tar.gz'
    tar -C '${REMOTE_DIR}' -xzf '${RELEASE_BACKUP_DIR}/prev_code.tar.gz'
    systemctl restart '${SERVICE_NAME}'
    sleep 2
    systemctl is-active --quiet '${SERVICE_NAME}'
  "; then
    echo "Code restored. PostgreSQL dump and configuration retained in ${RELEASE_BACKUP_DIR}." >&2
  else
    echo "ERROR: Automatic rollback failed. Inspect ${SERVICE_NAME} and ${RELEASE_BACKUP_DIR}." >&2
  fi
}
trap rollback_remote ERR

echo "==> Backing up DB, code snapshot, and config metadata into ${RELEASE_BACKUP_DIR}..."
ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "
  set -euo pipefail
  umask 077
  test \"\$(systemctl show -p WorkingDirectory --value '${SERVICE_NAME}')\" = '${REMOTE_DIR}'
  test -d '${REMOTE_DIR}'
  mkdir -p /var/backups/schoolflow/releases
  mkdir -m 700 '${RELEASE_BACKUP_DIR}'
  printf 'SERVICE_NAME=%s\nREMOTE_DIR=%s\nTARGET_VERSION=%s\nTS=%s\n' '${SERVICE_NAME}' '${REMOTE_DIR}' '${SERVER_VERSION}' '${TS}' > '${RELEASE_BACKUP_DIR}/release.meta'
  if [[ -d '${REMOTE_DIR}' ]]; then
    tar -C '${REMOTE_DIR}' --exclude='__pycache__' --exclude='*.db' --exclude='media_storage' -czf '${RELEASE_BACKUP_DIR}/prev_code.tar.gz' .
    chmod 600 '${RELEASE_BACKUP_DIR}/prev_code.tar.gz'
  fi
  if [[ -f '${REMOTE_DIR}/.env' ]]; then
    cp -p '${REMOTE_DIR}/.env' '${RELEASE_BACKUP_DIR}/env.backup'
    chmod 600 '${RELEASE_BACKUP_DIR}/env.backup'
  fi
  ETC_ENV='/etc/schoolflow/schoolflow.env'
  PG_DB='schoolflow'
  if [[ '${SERVICE_NAME}' == *dev* ]]; then
    ETC_ENV='/etc/schoolflow/schoolflow-dev.env'
    PG_DB='schoolflow_dev'
  fi
  if [[ -f \"\$ETC_ENV\" ]]; then
    cp -p \"\$ETC_ENV\" '${RELEASE_BACKUP_DIR}/etc_env.backup'
    chmod 600 '${RELEASE_BACKUP_DIR}/etc_env.backup'
  fi
  su - postgres -c \"pg_dump -Fc --no-owner --no-privileges \${PG_DB}\" > \"${RELEASE_BACKUP_DIR}/\${PG_DB}.dump\"
  test -s \"${RELEASE_BACKUP_DIR}/\${PG_DB}.dump\"
  pg_restore -l \"${RELEASE_BACKUP_DIR}/\${PG_DB}.dump\" > /dev/null
  for f in '${REMOTE_DIR}'/*.db; do
    if [[ -f \"\$f\" ]]; then
      cp -p \"\$f\" '${RELEASE_BACKUP_DIR}/'
      chmod 600 '${RELEASE_BACKUP_DIR}/'\$(basename \"\$f\")
    fi
  done
  df -h '${REMOTE_DIR}' | tail -n 1
"

echo "==> Uploading and verifying release archive checksum..."
scp "${SCP_OPTS[@]}" "$TARBALL" "$SHA_FILE" "${VPS_USER}@${VPS_HOST}:${RELEASE_BACKUP_DIR}/"
REMOTE_TAR="${RELEASE_BACKUP_DIR}/$(basename "$TARBALL")"

ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "
  cd '${RELEASE_BACKUP_DIR}' && sha256sum -c '$(basename "$SHA_FILE")'
"

INSTALL_STARTED=1
ssh "${SSH_OPTS[@]}" "${VPS_USER}@${VPS_HOST}" "
  set -euo pipefail
  tar --no-same-owner -C '${REMOTE_DIR}' -xzf '${REMOTE_TAR}'
  if [[ '${SERVICE_NAME}' == *dev* ]]; then
    chown -R schoolflow-dev:schoolflow-dev '${REMOTE_DIR}'
  fi
  if [[ -n '${SERVICE_NAME}' ]]; then
    systemctl restart '${SERVICE_NAME}'
    for i in \$(seq 1 15); do
      if systemctl is-active --quiet '${SERVICE_NAME}'; then
        break
      fi
      sleep 1
    done
    systemctl is-active '${SERVICE_NAME}'
  fi
"

echo "==> Waiting for live /v1/health to report ${SERVER_VERSION} and schema >= ${MIN_SCHEMA}..."
python3 -B - "$VERIFY_URL" "$SERVER_VERSION" "$MIN_SCHEMA" <<'PY'
import json
import sys
import time
import urllib.request

base, version, min_schema = sys.argv[1:]
deadline = time.monotonic() + 35
last_result = "health endpoint did not answer"
while time.monotonic() < deadline:
    remaining = deadline - time.monotonic()
    try:
        with urllib.request.urlopen(base.rstrip("/") + "/v1/health", timeout=min(remaining, 4)) as response:
            health = json.load(response)
        actual_version = health.get("version")
        actual_schema = (health.get("cloud") or {}).get("schemaVersion")
        if actual_version == version and actual_schema is not None and int(actual_schema) >= int(min_schema):
            print(f"[OK] Ready: {actual_version}, schema {actual_schema}")
            break
        last_result = f"version {actual_version}, schema {actual_schema}"
    except (OSError, ValueError, AttributeError, TypeError) as error:
        last_result = str(error.code) if hasattr(error, "code") else type(error).__name__
    time.sleep(min(1, max(0, deadline - time.monotonic())))
else:
    sys.exit(f"Health readiness deadline exceeded: {last_result}")
PY

echo "==> Verifying live /v1/health, version (${SERVER_VERSION}), schema (>= ${MIN_SCHEMA}), and API routes..."
VERIFY_ARGS=("--expected-version" "$SERVER_VERSION" "--min-schema" "$MIN_SCHEMA")
if [[ "${VERIFY_URL}" == https://* ]]; then
  VERIFY_ARGS+=("--require-https")
fi
if [[ "${REQUIRE_CALLS:-0}" == "1" ]]; then
  VERIFY_ARGS+=("--require-calls")
fi
if [[ "${REQUIRE_GEMINI:-0}" == "1" ]]; then
  VERIFY_ARGS+=("--require-gemini")
fi
if [[ "${REQUIRE_CDZ_VERIFY:-0}" == "1" ]]; then
  VERIFY_ARGS+=("--require-cdz-verify")
fi
if [[ -n "${EXPECTED_CDZ_PROMPT:-}" ]]; then
  VERIFY_ARGS+=("--expected-cdz-prompt" "$EXPECTED_CDZ_PROMPT")
fi
if [[ "${VERIFY_SKIP_SOCIAL:-0}" == "1" ]]; then
  VERIFY_ARGS+=("--skip-social")
fi
python3 "$SCRIPT_DIR/verify_live_v19.py" "$VERIFY_URL" "${VERIFY_ARGS[@]}"

DEPLOY_SUCCEEDED=1
trap - ERR
echo "==> Skull Flow backend ${SERVER_VERSION} deployed and verified cleanly!"
echo "    Backup & rollback snapshot: ${RELEASE_BACKUP_DIR}"
