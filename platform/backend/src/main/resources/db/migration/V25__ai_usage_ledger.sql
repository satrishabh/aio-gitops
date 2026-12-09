-- One row per answered Sarvaikam AI request: who and how many tokens, never prompts or replies.
-- Drives the rolling 5-hour and weekly allowances; rows older than 8 days are pruned daily.
CREATE TABLE ai_usage_event (
    id BIGSERIAL PRIMARY KEY,
    subject VARCHAR(512) NOT NULL,
    at TIMESTAMP WITH TIME ZONE NOT NULL,
    tokens BIGINT NOT NULL
);
CREATE INDEX ix_ai_usage_event_subject_at ON ai_usage_event (subject, at);
CREATE INDEX ix_ai_usage_event_at ON ai_usage_event (at);
