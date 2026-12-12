#!/usr/bin/env bash
set -euo pipefail
if [[ "${EUID}" -ne 0 ]]; then echo "Run this script as root." >&2; exit 1; fi
SOURCE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="/opt/tv-ticket-agent"
BACKUP="/var/backups/tv-ticket-agent/deploy-$(date -u +%Y%m%dT%H%M%SZ)"
install -d -o root -g root -m 0700 "$BACKUP"
cp -a "$TARGET/main.py" "$BACKUP/main.py"
cp -a "$TARGET/device_admin.py" "$BACKUP/device_admin.py"
cp -a "$TARGET/migrations" "$BACKUP/migrations"
install -o root -g root -m 0644 "$SOURCE_DIR/main.py" "$TARGET/main.py.new"
/usr/bin/python3 -m py_compile "$TARGET/main.py.new"
mv "$TARGET/main.py.new" "$TARGET/main.py"
install -o root -g root -m 0644 "$SOURCE_DIR/device_admin.py" "$TARGET/device_admin.py"
install -o root -g root -m 0644 "$SOURCE_DIR/migrations/004_enrollment_rate_limit.sql" "$TARGET/migrations/004_enrollment_rate_limit.sql"
if ! systemctl restart tv-ticket-agent.service; then
  cp -a "$BACKUP/main.py" "$TARGET/main.py"
  cp -a "$BACKUP/device_admin.py" "$TARGET/device_admin.py"
  systemctl restart tv-ticket-agent.service || true
  echo "API restart failed; old application code restored. Additive migration, if applied, was retained." >&2
  exit 1
fi
for _ in $(seq 1 15); do
  if curl --fail --silent --show-error --max-time 3 http://127.0.0.1:8790/v1/ready >/dev/null; then
    echo "ticket API ready; backup=$BACKUP"
    exit 0
  fi
  sleep 1
done
echo "API did not become ready. Inspect journalctl -u tv-ticket-agent.service." >&2
exit 1
