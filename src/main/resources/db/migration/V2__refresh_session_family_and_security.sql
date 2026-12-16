-- =============================================================================
-- V2__refresh_session_family_and_security.sql
-- Phase 1 Auth Security Hardening (Expand/Contract zero-downtime compatible):
--   1. family_id & absolute_expires_at are added as NULLABLE in this phase so
--      rolling back to or co-running with FastAPI (which omits both columns on
--      INSERT) continues to work without NOT NULL violations.
--   2. Existing rotated chains are backfilled to their root session id via
--      recursive CTE so legacy refresh chains are also protected against reuse.
-- =============================================================================

ALTER TABLE refresh_sessions
    ADD COLUMN family_id VARCHAR(36),
    ADD COLUMN absolute_expires_at TIMESTAMPTZ;

WITH RECURSIVE chain AS (
    SELECT rs.id, rs.id AS root_id
    FROM refresh_sessions rs
    WHERE NOT EXISTS (
        SELECT 1 FROM refresh_sessions prev WHERE prev.replaced_by_id = rs.id
    )
    UNION ALL
    SELECT child.id, c.root_id
    FROM refresh_sessions child
    JOIN refresh_sessions parent ON parent.replaced_by_id = child.id
    JOIN chain c ON c.id = parent.id
)
UPDATE refresh_sessions rs
SET family_id = chain.root_id
FROM chain
WHERE rs.id = chain.id
  AND rs.family_id IS NULL;

UPDATE refresh_sessions
SET family_id = id
WHERE family_id IS NULL;

UPDATE refresh_sessions
SET absolute_expires_at = created_at + INTERVAL '90 days'
WHERE absolute_expires_at IS NULL;

CREATE INDEX ix_refresh_sessions_family_id ON refresh_sessions (family_id);
CREATE INDEX ix_refresh_sessions_replaced_by_id ON refresh_sessions (replaced_by_id)
    WHERE replaced_by_id IS NOT NULL;
