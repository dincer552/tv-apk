#!/usr/bin/env bash
set -euo pipefail
if [[ "${EUID}" -ne 0 ]]; then echo "Run this script as root." >&2; exit 1; fi
SOURCE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="/opt/tv-ticket-agent"
BACKUP="/var/backups/tv-ticket-agent/deploy-$(date -u +%Y%m%dT%H%M%SZ)"
DB="/var/lib/tv-ticket-agent/tickets.sqlite3"

# Never restart the isolated runner or worker while a real task is running.
python3 - "$DB" <<'PY'
import sqlite3,sys
c=sqlite3.connect(sys.argv[1])
rows=c.execute("SELECT ticket_id,status FROM tickets WHERE status IN ('running','validating')").fetchall()
if rows:
    print("Deployment postponed; active tickets exist:", rows)
    raise SystemExit(2)
PY

install -d -o root -g root -m 0700 "$BACKUP"
for name in main.py device_admin.py worker.py qoder_runner.py github_app.py portal_auth.py; do
  cp -a "$TARGET/$name" "$BACKUP/$name"
done
cp -a "$TARGET/migrations" "$BACKUP/migrations"

rollback() {
  echo "Deployment failed; restoring previous ticket services." >&2
  for name in main.py device_admin.py worker.py qoder_runner.py github_app.py portal_auth.py; do
    cp -a "$BACKUP/$name" "$TARGET/$name"
  done
  cp -a "$BACKUP/migrations" "$TARGET/migrations"
  systemctl restart tv-ticket-qoder-runner.service || true
  systemctl restart tv-ticket-agent.service || true
  systemctl restart tv-ticket-worker.service || true
}
trap rollback ERR

install -o root -g root -m 0644 "$SOURCE_DIR/main.py" "$TARGET/main.py.new"
install -o root -g root -m 0644 "$SOURCE_DIR/device_admin.py" "$TARGET/device_admin.py.new"
install -o root -g tv-ticket-agent -m 0640 "$SOURCE_DIR/portal_auth.py" "$TARGET/portal_auth.py.new"
install -o root -g tv-ticket-agent -m 0640 "$SOURCE_DIR/worker.py" "$TARGET/worker.py.new"
install -o root -g tv-ticket-agent -m 0640 "$SOURCE_DIR/github_app.py" "$TARGET/github_app.py.new" "$TARGET/portal_auth.py.new"
install -o root -g tv-ticket-agent -m 0640 "$SOURCE_DIR/qoder_runner.py" "$TARGET/qoder_runner.py.new"
install -o root -g root -m 0644 "$SOURCE_DIR/migrations/004_enrollment_rate_limit.sql" "$TARGET/migrations/004_enrollment_rate_limit.sql"
install -o root -g root -m 0644 "$SOURCE_DIR/migrations/005_portal_accounts.sql" "$TARGET/migrations/005_portal_accounts.sql"
install -o root -g root -m 0644 "$SOURCE_DIR/migrations/006_password_reset_tokens.sql" "$TARGET/migrations/006_password_reset_tokens.sql"

/usr/bin/python3 -m py_compile "$TARGET/main.py.new" "$TARGET/device_admin.py.new" "$TARGET/worker.py.new" "$TARGET/qoder_runner.py.new" "$TARGET/github_app.py.new" "$TARGET/portal_auth.py.new"
mv "$TARGET/main.py.new" "$TARGET/main.py"
mv "$TARGET/device_admin.py.new" "$TARGET/device_admin.py"
mv "$TARGET/portal_auth.py.new" "$TARGET/portal_auth.py"
mv "$TARGET/worker.py.new" "$TARGET/worker.py"
mv "$TARGET/github_app.py.new" "$TARGET/github_app.py"
mv "$TARGET/qoder_runner.py.new" "$TARGET/qoder_runner.py"

systemctl restart tv-ticket-qoder-runner.service
systemctl restart tv-ticket-agent.service
systemctl restart tv-ticket-worker.service

for _ in $(seq 1 20); do
  if curl --fail --silent --show-error --max-time 3 http://127.0.0.1:8790/v1/ready >/dev/null \
    && systemctl is-active --quiet tv-ticket-qoder-runner.socket \
    && systemctl is-active --quiet tv-ticket-qoder-runner.service \
    && systemctl is-active --quiet tv-ticket-agent.service \
    && systemctl is-active --quiet tv-ticket-worker.service; then
    trap - ERR
    echo "ticket API, worker and isolated Qoder runner ready; backup=$BACKUP"
    exit 0
  fi
  sleep 1
done
echo "Ticket services did not become ready. Inspect systemd journal." >&2
exit 1
