CREATE TABLE ticket_enrollment_rate (
 client_hash TEXT NOT NULL,
 window_start INTEGER NOT NULL,
 attempt_count INTEGER NOT NULL,
 PRIMARY KEY(client_hash,window_start)
);
CREATE INDEX idx_ticket_enrollment_rate_window ON ticket_enrollment_rate(window_start);
