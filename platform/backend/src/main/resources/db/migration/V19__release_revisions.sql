-- GitOps commit that holds each deploy's desired state, so a rollout counts as complete only when Argo CD has
-- synced a revision that contains it (IMPLEMENTATION.md, remaining item 5). Additive only; old rows stay null.
ALTER TABLE promotions ADD COLUMN gitops_commit VARCHAR(40);
ALTER TABLE ci_runs ADD COLUMN release_commit VARCHAR(40);
ALTER TABLE ci_runs ADD COLUMN release_committed_at TIMESTAMPTZ;
