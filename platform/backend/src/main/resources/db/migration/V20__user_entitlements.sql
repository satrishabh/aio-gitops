-- Background work re-checks the acting user's entitlement before it runs (IMPLEMENTATION.md, remaining item 6).
-- access_tier is recorded at each login from the identity provider's roles; an administrator can suspend a user,
-- which stops their sign-in, their open sessions and any work queued on their behalf. Additive only.
ALTER TABLE app_users ADD COLUMN access_tier VARCHAR(20);
ALTER TABLE app_users ADD COLUMN suspended_at TIMESTAMPTZ;
ALTER TABLE app_users ADD COLUMN suspended_by VARCHAR(200);
