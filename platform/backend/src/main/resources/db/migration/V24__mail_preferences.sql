-- Opt-in product mail (DPDP Act 2023): one row per user who has chosen. The email is kept only while consent is on;
-- withdrawing (toggle or the unsubscribe link) clears it and its unsubscribe token (random, made at consent).
CREATE TABLE mail_preferences (
    subject VARCHAR(512) PRIMARY KEY,
    email VARCHAR(320),
    product_mails BOOLEAN NOT NULL DEFAULT FALSE,
    consented_at TIMESTAMP WITH TIME ZONE,
    withdrawn_at TIMESTAMP WITH TIME ZONE,
    unsubscribe_token VARCHAR(64) UNIQUE,
    last_notice_day DATE,
    last_notice_kind VARCHAR(32)
);
