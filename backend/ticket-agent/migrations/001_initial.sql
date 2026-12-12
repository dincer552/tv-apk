CREATE TABLE ticket_devices (
 device_id TEXT PRIMARY KEY, public_key_pem TEXT NOT NULL, label TEXT NOT NULL DEFAULT '',
 created_at TEXT NOT NULL, last_seen_at TEXT, revoked_at TEXT
);
CREATE TABLE tickets (
 ticket_id TEXT PRIMARY KEY, device_id TEXT NOT NULL REFERENCES ticket_devices(device_id),
 idempotency_key TEXT NOT NULL, request_hash TEXT NOT NULL, title TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('queued','running','needs_user','validating','resolved','unanswered','failed','cancelled')),
 app_version TEXT NOT NULL, device_json TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
 UNIQUE(device_id,idempotency_key)
);
CREATE INDEX idx_tickets_device_updated ON tickets(device_id,updated_at DESC);
CREATE INDEX idx_tickets_status_updated ON tickets(status,updated_at DESC);
CREATE TABLE ticket_attempts (
 attempt_id TEXT PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 attempt_number INTEGER NOT NULL, status TEXT NOT NULL CHECK(status IN ('queued','running','needs_user','validating','resolved','unanswered','failed','cancelled')),
 worker TEXT, started_at TEXT, ended_at TEXT, result TEXT, branch TEXT, commit_sha TEXT, request_key TEXT, created_at TEXT NOT NULL,
 UNIQUE(ticket_id,attempt_number), UNIQUE(ticket_id,request_key)
);
CREATE INDEX idx_attempts_ticket_number ON ticket_attempts(ticket_id,attempt_number);
CREATE TABLE ticket_messages (
 message_id TEXT PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 sender TEXT NOT NULL CHECK(sender IN ('user','agent','system')), kind TEXT NOT NULL, body TEXT NOT NULL, created_at TEXT NOT NULL
);
CREATE INDEX idx_messages_ticket_created ON ticket_messages(ticket_id,created_at);
CREATE TABLE ticket_events (
 event_id TEXT PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 attempt_id TEXT REFERENCES ticket_attempts(attempt_id) ON DELETE RESTRICT, type TEXT NOT NULL,
 level TEXT NOT NULL CHECK(level IN ('debug','info','warning','error')), message TEXT NOT NULL,
 payload_redacted TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL
);
CREATE INDEX idx_events_ticket_created ON ticket_events(ticket_id,created_at,event_id);
CREATE TABLE ticket_artifacts (
 artifact_id TEXT PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 attempt_id TEXT REFERENCES ticket_attempts(attempt_id) ON DELETE RESTRICT,
 kind TEXT NOT NULL CHECK(kind IN ('pr','commit','apk','release','workflow','other')),
 url TEXT, commit_sha TEXT, apk_sha256 TEXT, metadata_json TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL
);
CREATE INDEX idx_artifacts_ticket_created ON ticket_artifacts(ticket_id,created_at);
CREATE TABLE ticket_device_nonces (
 device_id TEXT NOT NULL REFERENCES ticket_devices(device_id) ON DELETE CASCADE, nonce TEXT NOT NULL,
 expires_at TEXT NOT NULL, PRIMARY KEY(device_id,nonce)
);
CREATE TABLE ticket_device_rate (
 device_id TEXT NOT NULL REFERENCES ticket_devices(device_id) ON DELETE CASCADE,
 minute_bucket INTEGER NOT NULL, request_count INTEGER NOT NULL, PRIMARY KEY(device_id,minute_bucket)
);
