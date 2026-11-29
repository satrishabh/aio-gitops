-- Durable operations: a user's intent that spans the database and external systems (GitHub, Argo CD, Kubernetes,
-- Tekton), recorded before any external call so it can be resumed after a failure or a restart.
-- First user: project onboarding (docs/architecture/README.md section 5.1). Additive only.
CREATE TABLE operations (
    id              BIGSERIAL    PRIMARY KEY,
    type            VARCHAR(40)  NOT NULL,
    project_id      BIGINT       REFERENCES projects(id) ON DELETE CASCADE,
    actor           VARCHAR(100) NOT NULL,
    actor_subject   VARCHAR(300),
    -- JSON of the authorized command (no secrets)
    params          TEXT,
    -- RUNNING, RETRY_SCHEDULED, SUCCEEDED, MANUAL_INTERVENTION
    status          VARCHAR(30)  NOT NULL,
    attempts        INTEGER      NOT NULL DEFAULT 0,
    last_error      VARCHAR(500),
    next_attempt_at TIMESTAMPTZ,
    -- a RUNNING operation whose lease has passed was abandoned (pod stopped) and may be claimed again
    lease_until     TIMESTAMPTZ,
    version         BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at     TIMESTAMPTZ
);
CREATE INDEX operations_status_next_idx ON operations (status, next_attempt_at);
CREATE INDEX operations_project_idx ON operations (project_id);

CREATE TABLE operation_steps (
    id           BIGSERIAL    PRIMARY KEY,
    operation_id BIGINT       NOT NULL REFERENCES operations(id) ON DELETE CASCADE,
    step_key     VARCHAR(40)  NOT NULL,
    position     INTEGER      NOT NULL,
    -- PENDING, DONE, SKIPPED, WARNING, FAILED
    status       VARCHAR(20)  NOT NULL,
    attempts     INTEGER      NOT NULL DEFAULT 0,
    detail       VARCHAR(500),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT operation_steps_key_uq UNIQUE (operation_id, step_key)
);
