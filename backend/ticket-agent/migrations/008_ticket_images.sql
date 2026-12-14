CREATE TABLE ticket_artifacts_new (
 artifact_id TEXT PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 attempt_id TEXT REFERENCES ticket_attempts(attempt_id) ON DELETE RESTRICT,
 kind TEXT NOT NULL CHECK(kind IN ('pr','commit','apk','release','workflow','image','other')),
 url TEXT, commit_sha TEXT, apk_sha256 TEXT, metadata_json TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL
);
INSERT INTO ticket_artifacts_new SELECT artifact_id,ticket_id,attempt_id,kind,url,commit_sha,apk_sha256,metadata_json,created_at FROM ticket_artifacts;
DROP TABLE ticket_artifacts;
ALTER TABLE ticket_artifacts_new RENAME TO ticket_artifacts;
CREATE INDEX idx_artifacts_ticket_created ON ticket_artifacts(ticket_id,created_at);

CREATE TABLE ticket_images (
 image_id TEXT PRIMARY KEY,
 ticket_id TEXT NOT NULL REFERENCES tickets(ticket_id) ON DELETE RESTRICT,
 attempt_id TEXT NOT NULL REFERENCES ticket_attempts(attempt_id) ON DELETE RESTRICT,
 filename TEXT NOT NULL,
 content_type TEXT NOT NULL,
 sha256 TEXT NOT NULL,
 size_bytes INTEGER NOT NULL,
 data BLOB NOT NULL,
 created_at TEXT NOT NULL
);
CREATE INDEX idx_ticket_images_ticket ON ticket_images(ticket_id);
