-- =============================================================================
-- V4__product_flavors_3d_coordinates.sql
-- Phase 4 ADR-0001: Precomputed 3D Flavor Universe coordinates decoupled from
-- synchronous lookup/UMAP inference.
-- =============================================================================

CREATE TABLE IF NOT EXISTS flavor_models (
    version VARCHAR(64) PRIMARY KEY,
    dims INTEGER NOT NULL DEFAULT 3,
    cube NUMERIC(5, 2) NOT NULL DEFAULT 4.00,
    scaling VARCHAR(16) NOT NULL DEFAULT 'isotropic',
    sample_count INTEGER NOT NULL DEFAULT 0,
    is_active BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_flavor_models_dims CHECK (dims >= 2 AND dims <= 16),
    CONSTRAINT ck_flavor_models_scaling CHECK (scaling IN ('isotropic', 'anisotropic'))
);

CREATE TABLE IF NOT EXISTS product_flavors (
    product_id TEXT PRIMARY KEY REFERENCES products(id) ON DELETE CASCADE,
    model_version VARCHAR(64) NOT NULL REFERENCES flavor_models(version),
    x DOUBLE PRECISION NOT NULL,
    y DOUBLE PRECISION NOT NULL,
    z DOUBLE PRECISION NOT NULL,
    scores JSONB NOT NULL DEFAULT '{}'::jsonb,
    coverage NUMERIC(5, 3) NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_product_flavors_scores CHECK (jsonb_typeof(scores) = 'object'),
    CONSTRAINT ck_product_flavors_coverage CHECK (coverage >= 0 AND coverage <= 1)
);

CREATE INDEX IF NOT EXISTS ix_product_flavors_model_version
    ON product_flavors (model_version);

-- Guarantee at most one active 3D coordinate model at any time
CREATE UNIQUE INDEX IF NOT EXISTS uq_flavor_models_single_active
    ON flavor_models ((1))
    WHERE is_active = true;
