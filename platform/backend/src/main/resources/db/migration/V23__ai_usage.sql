-- Daily Claude usage per user through the AI gateway (platform-provided Claude for approved apps).
-- Counts only: no prompts or replies are stored.
CREATE TABLE ai_usage (
    id BIGSERIAL PRIMARY KEY,
    subject VARCHAR(512) NOT NULL,
    day DATE NOT NULL,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    requests INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT uq_ai_usage_subject_day UNIQUE (subject, day)
);
