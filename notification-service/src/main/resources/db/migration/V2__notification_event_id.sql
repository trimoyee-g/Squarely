ALTER TABLE notifications ADD COLUMN event_id TEXT;
ALTER TABLE notifications ADD CONSTRAINT uq_notification_event_user UNIQUE (event_id, user_id);
