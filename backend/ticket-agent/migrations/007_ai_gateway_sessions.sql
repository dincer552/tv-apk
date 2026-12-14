CREATE TABLE ai_gateway_sessions (
 session_id TEXT PRIMARY KEY,
 device_id TEXT NOT NULL REFERENCES ticket_devices(device_id) ON DELETE CASCADE,
 token_hash TEXT NOT NULL UNIQUE,
 created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 last_seen_at TEXT NOT NULL,
 revoked_at TEXT
);
CREATE INDEX idx_ai_gateway_sessions_device ON ai_gateway_sessions(device_id,expires_at,revoked_at);
CREATE TABLE ai_gateway_login_attempts (
 client_hash TEXT NOT NULL,
 window_start INTEGER NOT NULL,
 failure_count INTEGER NOT NULL,
 PRIMARY KEY(client_hash,window_start)
);
CREATE INDEX idx_ai_gateway_login_attempts_window ON ai_gateway_login_attempts(window_start);
