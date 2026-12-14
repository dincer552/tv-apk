CREATE TABLE portal_password_reset_tokens (
 token_hash TEXT PRIMARY KEY,
 account_id TEXT NOT NULL REFERENCES portal_accounts(user_id) ON DELETE CASCADE,
 created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 consumed_at TEXT
);
CREATE INDEX idx_password_reset_account ON portal_password_reset_tokens(account_id,created_at);
CREATE INDEX idx_password_reset_expiry ON portal_password_reset_tokens(expires_at,consumed_at);
