-- Operations that outlive their project row (project deletion: the tombstone) are found by name, not by project_id,
-- which is NULL for them so the ON DELETE CASCADE from projects does not remove the tombstone. Additive only.
ALTER TABLE operations ADD COLUMN resource_name VARCHAR(100);
CREATE INDEX operations_type_resource_idx ON operations (type, resource_name, status);
