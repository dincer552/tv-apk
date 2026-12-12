ALTER TABLE ticket_devices ADD COLUMN permissions_json TEXT NOT NULL DEFAULT '["tickets:read","tickets:create","tickets:reply","tickets:cancel"]';
