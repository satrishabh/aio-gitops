-- Per-user GitHub App connections (docs/architecture/GITHUB-AND-DELIVERY.md, stage 1). Additive only.
-- One row per AIO user (issuer|subject). Tokens are AES-GCM encrypted by the platform (CredentialCipher, key id in
-- key_id); they are never returned by the API. Linked by GitHub's numeric user id, never by email or login.
CREATE TABLE github_connections (
    id                 BIGSERIAL    PRIMARY KEY,
    owner_subject      VARCHAR(300) NOT NULL UNIQUE,
    github_user_id     BIGINT       NOT NULL,
    github_login       VARCHAR(100) NOT NULL,
    -- CONNECTED, REVOKED (user withdrew authorization on GitHub), DISCONNECTED (user disconnected in AIO)
    status             VARCHAR(20)  NOT NULL,
    access_token_enc   TEXT,
    access_expires_at  TIMESTAMPTZ,
    refresh_token_enc  TEXT,
    refresh_expires_at TIMESTAMPTZ,
    key_id             VARCHAR(20),
    connected_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
-- a GitHub account is connected to at most one AIO user at a time
CREATE UNIQUE INDEX github_connections_user_connected_uq ON github_connections (github_user_id) WHERE status = 'CONNECTED';

-- Which credential a project's repository operations use. Every existing project is platform-managed (the
-- configured platform token); USER (a GitHub App connection) is introduced by later stages, never as a fallback.
ALTER TABLE projects ADD COLUMN source_credential VARCHAR(20) NOT NULL DEFAULT 'PLATFORM';
