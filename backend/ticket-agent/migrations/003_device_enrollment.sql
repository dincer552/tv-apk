CREATE TABLE ticket_enrollment_codes (
 code_hash TEXT PRIMARY KEY,
 label TEXT NOT NULL DEFAULT '',
 created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 consumed_at TEXT
);
CREATE INDEX idx_ticket_enrollment_expiry ON ticket_enrollment_codes(expires_at,consumed_at);
