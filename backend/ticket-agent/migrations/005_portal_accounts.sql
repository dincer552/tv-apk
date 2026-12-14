CREATE TABLE portal_accounts (
 user_id TEXT PRIMARY KEY,
 email TEXT NOT NULL COLLATE NOCASE UNIQUE,
 display_name TEXT NOT NULL,
 password_hash TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('pending','approved','rejected','disabled')),
 is_admin INTEGER NOT NULL DEFAULT 0 CHECK(is_admin IN (0,1)),
 must_change_password INTEGER NOT NULL DEFAULT 0 CHECK(must_change_password IN (0,1)),
 created_at TEXT NOT NULL,
 updated_at TEXT NOT NULL,
 last_login_at TEXT,
 approved_at TEXT,
 approved_by TEXT
);
CREATE INDEX idx_portal_accounts_status_created ON portal_accounts(status,created_at);
CREATE TABLE portal_sessions (
 session_hash TEXT PRIMARY KEY,
 account_id TEXT NOT NULL REFERENCES portal_accounts(user_id) ON DELETE CASCADE,
 csrf_hash TEXT NOT NULL,
 created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 revoked_at TEXT
);
CREATE INDEX idx_portal_sessions_account ON portal_sessions(account_id,expires_at);
CREATE INDEX idx_portal_sessions_expiry ON portal_sessions(expires_at,revoked_at);
CREATE TABLE portal_device_links (
 request_id TEXT PRIMARY KEY,
 device_id TEXT NOT NULL,
 label TEXT NOT NULL,
 public_key_pem TEXT NOT NULL,
 browser_token_hash TEXT NOT NULL,
 poll_secret_hash TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('pending','approved','rejected','expired')),
 account_id TEXT REFERENCES portal_accounts(user_id),
 created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 approved_at TEXT,
 approved_by TEXT
);
CREATE INDEX idx_portal_device_links_device_status ON portal_device_links(device_id,status);
CREATE INDEX idx_portal_device_links_expiry ON portal_device_links(expires_at,status);
CREATE TABLE portal_rate_limits (
 client_hash TEXT NOT NULL,
 action TEXT NOT NULL,
 window_bucket INTEGER NOT NULL,
 request_count INTEGER NOT NULL,
 PRIMARY KEY(client_hash,action,window_bucket)
);
CREATE INDEX idx_portal_rate_window ON portal_rate_limits(window_bucket);
ALTER TABLE ticket_devices ADD COLUMN account_id TEXT REFERENCES portal_accounts(user_id);
CREATE INDEX idx_ticket_devices_account ON ticket_devices(account_id,revoked_at);
