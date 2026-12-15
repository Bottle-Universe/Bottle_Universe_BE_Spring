-- =============================================================================
-- V2__refresh_session_family_and_security.sql
-- Phase 1 Auth Security Hardening:
--   1. family_id: links rotated refresh tokens into a session family so reuse
--      of a previously rotated token revokes the entire family immediately.
--   2. absolute_expires_at: enforces a hard 90-day session lifetime regardless
--      of sliding 30-day refresh rotations.
-- =============================================================================

ALTER TABLE refresh_sessions
    ADD COLUMN family_id VARCHAR(36),
    ADD COLUMN absolute_expires_at TIMESTAMPTZ;

UPDATE refresh_sessions
SET family_id = id
WHERE family_id IS NULL;

UPDATE refresh_sessions
SET absolute_expires_at = created_at + INTERVAL '90 days'
WHERE absolute_expires_at IS NULL;

ALTER TABLE refresh_sessions
    ALTER COLUMN family_id SET NOT NULL,
    ALTER COLUMN absolute_expires_at SET NOT NULL;

CREATE INDEX ix_refresh_sessions_family_id ON refresh_sessions (family_id);
