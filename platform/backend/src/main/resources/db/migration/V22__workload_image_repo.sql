-- The repository workloads pull from when a project's approved delivery configuration uses an external registry
-- (host/repository). Null for the managed registry, where projects.image_repo is used. Additive only.
ALTER TABLE projects ADD COLUMN workload_image_repo VARCHAR(300);
