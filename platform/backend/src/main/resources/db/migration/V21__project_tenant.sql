-- Mirror of each project's GitOps `tenant:` value (apps/<project>/values-<env>.yaml stays the source of truth),
-- so the platform can place projects of a dedicated tenant in their own namespaces (docs/TENANT-ISOLATION.md §6).
ALTER TABLE projects ADD COLUMN tenant VARCHAR(63);
