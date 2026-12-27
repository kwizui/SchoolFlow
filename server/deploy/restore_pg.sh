#!/usr/bin/env bash
set -euo pipefail
# Verified PostgreSQL restore helper for School Flow 1.8
if [ $# -ne 1 ] || [ ! -f "$1" ]; then
  echo "Usage: $0 /var/backups/schoolflow/pg/schoolflow_<timestamp>.dump"
  exit 1
fi
DUMP="$1"
echo "Stopping schoolflow-backend.service before restore..."
systemctl stop schoolflow-backend.service
su - postgres -c "pg_restore --clean --if-exists --no-owner --no-privileges -d schoolflow" < "$DUMP"
su - postgres -c "psql -d schoolflow -c 'GRANT ALL ON ALL TABLES IN SCHEMA public TO schoolflow; GRANT ALL ON ALL SEQUENCES IN SCHEMA public TO schoolflow;'"
systemctl start schoolflow-backend.service
echo "Restore complete from $DUMP"
