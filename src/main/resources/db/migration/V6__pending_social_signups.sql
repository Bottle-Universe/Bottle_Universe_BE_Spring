CREATE TABLE pending_social_signups (
    token_hash VARCHAR(64) PRIMARY KEY,
    provider TEXT NOT NULL,
    provider_subject TEXT NOT NULL,
    email TEXT,
    email_verified BOOLEAN NOT NULL,
    display_name TEXT,
    provider_refresh_token TEXT,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_pending_social_signups_expires_at ON pending_social_signups (expires_at);
