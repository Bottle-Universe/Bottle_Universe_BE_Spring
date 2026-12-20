-- Durable outbox for retrying external provider token revocations (e.g., orphaned/expired Apple refresh tokens)
-- and lookup index on pending_social_signups(provider, provider_subject) for invalidation on account deletion.
CREATE TABLE provider_revoke_outbox (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    provider VARCHAR(20) NOT NULL,
    token_value TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error_reason TEXT,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_provider_revoke_outbox_provider CHECK (provider IN ('apple')),
    CONSTRAINT ck_provider_revoke_outbox_attempts CHECK (attempts >= 0)
);

CREATE INDEX ix_provider_revoke_outbox_due
    ON provider_revoke_outbox (next_attempt_at, created_at);

CREATE INDEX ix_pending_social_signups_provider_subject
    ON pending_social_signups (provider, provider_subject);
