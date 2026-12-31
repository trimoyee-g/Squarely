-- The default covers inserts from instances still running the previous version during a deploy.
ALTER TABLE users ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

-- Past renames were never recorded, so created_at is the best value we have for existing rows.
UPDATE users SET updated_at = created_at;
