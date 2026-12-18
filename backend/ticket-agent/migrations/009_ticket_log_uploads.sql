CREATE TABLE ticket_log_uploads (
 upload_id TEXT PRIMARY KEY,
 device_id TEXT NOT NULL REFERENCES ticket_devices(device_id) ON DELETE RESTRICT,
 upload_key TEXT NOT NULL,
 local_date TEXT NOT NULL,
 filename TEXT NOT NULL,
 content_type TEXT NOT NULL DEFAULT 'application/gzip',
 compressed_size INTEGER NOT NULL,
 uncompressed_size INTEGER NOT NULL,
 chunk_size INTEGER NOT NULL,
 chunk_count INTEGER NOT NULL,
 sha256 TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('uploading','verified','failed')),
 stored_path TEXT,
 stored_sha256 TEXT,
 stored_uncompressed_size INTEGER NOT NULL DEFAULT 0,
 accepted_events INTEGER NOT NULL DEFAULT 0,
 created_at TEXT NOT NULL,
 updated_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 verified_at TEXT,
 UNIQUE(device_id,upload_key)
);
CREATE INDEX idx_ticket_log_upload_device_status ON ticket_log_uploads(device_id,status,created_at);
CREATE TABLE ticket_log_upload_chunks (
 upload_id TEXT NOT NULL REFERENCES ticket_log_uploads(upload_id) ON DELETE CASCADE,
 chunk_index INTEGER NOT NULL,
 sha256 TEXT NOT NULL,
 size_bytes INTEGER NOT NULL,
 created_at TEXT NOT NULL,
 PRIMARY KEY(upload_id,chunk_index)
);
