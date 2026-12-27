#!/usr/bin/env bash
set -euo pipefail
# Automated daily PostgreSQL backup for School Flow 1.8 (14-day retention)
BACKUP_DIR="/var/backups/schoolflow/pg"
mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"
TS=$(date -u +%Y%m%d_%H%M%S)
OUT="${BACKUP_DIR}/schoolflow_${TS}.dump"
su - postgres -c "pg_dump -Fc --no-owner --no-privileges schoolflow" > "$OUT"
chmod 600 "$OUT"
# Prune backups older than 14 days
find "$BACKUP_DIR" -name "schoolflow_*.dump" -type f -mtime +14 -delete
echo "Backup saved: $OUT ($(stat -c%s "$OUT") bytes)"
