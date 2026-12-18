CREATE TABLE ticket_drafts (
 draft_id TEXT PRIMARY KEY,
 device_id TEXT NOT NULL REFERENCES ticket_devices(device_id) ON DELETE CASCADE,
 idempotency_key TEXT NOT NULL,
 request_hash TEXT NOT NULL,
 title TEXT NOT NULL,
 note TEXT NOT NULL,
 app_version TEXT NOT NULL,
 device_json TEXT NOT NULL DEFAULT '{}',
 log_upload_id TEXT REFERENCES ticket_log_uploads(upload_id) ON DELETE RESTRICT,
 log_local_date TEXT,
 log_sha256 TEXT,
 log_source_sha256 TEXT,
 log_stored_bytes INTEGER NOT NULL DEFAULT 0,
 log_uncompressed_bytes INTEGER NOT NULL DEFAULT 0,
 log_event_count INTEGER NOT NULL DEFAULT 0,
 status TEXT NOT NULL CHECK(status IN ('draft','submitted','discarded')),
 submitted_ticket_id TEXT REFERENCES tickets(ticket_id) ON DELETE SET NULL,
 created_at TEXT NOT NULL,
 updated_at TEXT NOT NULL,
 expires_at TEXT NOT NULL,
 UNIQUE(device_id,idempotency_key)
);
CREATE INDEX idx_ticket_drafts_device_status ON ticket_drafts(device_id,status,updated_at DESC);
CREATE TABLE ticket_draft_images (
 image_id TEXT PRIMARY KEY,
 draft_id TEXT NOT NULL REFERENCES ticket_drafts(draft_id) ON DELETE CASCADE,
 filename TEXT NOT NULL,
 content_type TEXT NOT NULL,
 sha256 TEXT NOT NULL,
 size_bytes INTEGER NOT NULL,
 data BLOB NOT NULL,
 created_at TEXT NOT NULL
);
CREATE INDEX idx_ticket_draft_images_draft ON ticket_draft_images(draft_id);
CREATE TABLE ticket_log_attachments (
 attachment_id TEXT PRIMARY KEY,
 ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE CASCADE,
 upload_id TEXT NOT NULL REFERENCES ticket_log_uploads(upload_id) ON DELETE RESTRICT,
 local_date TEXT NOT NULL,
 source_sha256 TEXT NOT NULL,
 stored_sha256 TEXT NOT NULL,
 stored_size_bytes INTEGER NOT NULL,
 uncompressed_size_bytes INTEGER NOT NULL,
 stored_uncompressed_size_bytes INTEGER NOT NULL DEFAULT 0,
 accepted_events INTEGER NOT NULL,
 attached_at TEXT NOT NULL,
 UNIQUE(ticket_id,upload_id)
);
CREATE INDEX idx_ticket_log_attachments_ticket ON ticket_log_attachments(ticket_id,attached_at);
