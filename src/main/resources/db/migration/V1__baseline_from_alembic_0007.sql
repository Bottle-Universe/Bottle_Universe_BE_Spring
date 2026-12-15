-- =============================================================================
-- V1__baseline_from_alembic_0007.sql
-- Bottle Universe PostgreSQL 16 Baseline Schema (Alembic 0001 ~ 0007 parity)
--
-- * Fresh DB (local / Testcontainers): creates all 11 tables, 1 materialized
--   view (product_term_stats), and 1 trigger function (catalog_search_document).
-- * Existing Alembic 0007 DB: skipped via spring.flyway.baseline-on-migrate=true
--   with baseline-version=1 so existing rows are preserved with zero loss.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. Authentication (Alembic 0001_auth)
-- -----------------------------------------------------------------------------
CREATE TABLE users (
    id VARCHAR(36) PRIMARY KEY,
    email VARCHAR(320),
    password_hash VARCHAR(255),
    display_name VARCHAR(100),
    nickname VARCHAR(20) NOT NULL,
    nickname_key VARCHAR(20) NOT NULL,
    is_email_verified BOOLEAN NOT NULL,
    is_active BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT users_email_key UNIQUE (email)
);

CREATE INDEX ix_users_email ON users (email);
CREATE INDEX ix_users_nickname ON users (nickname);
CREATE UNIQUE INDEX ix_users_nickname_key ON users (nickname_key);

CREATE TABLE social_accounts (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider VARCHAR(20) NOT NULL,
    provider_subject VARCHAR(255) NOT NULL,
    email VARCHAR(320),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT social_accounts_provider_provider_subject_key UNIQUE (provider, provider_subject)
);

CREATE INDEX ix_social_accounts_user_id ON social_accounts (user_id);

CREATE TABLE email_verifications (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ
);

CREATE INDEX ix_email_verifications_user_id ON email_verifications (user_id);
CREATE INDEX ix_email_verifications_token_hash ON email_verifications (token_hash);

CREATE TABLE refresh_sessions (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    replaced_by_id VARCHAR(36),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_refresh_sessions_user_id ON refresh_sessions (user_id);
CREATE INDEX ix_refresh_sessions_token_hash ON refresh_sessions (token_hash);

-- -----------------------------------------------------------------------------
-- 2. Catalog, Provenance & Global DF Stats (Alembic 0002 + 0005 + 0007)
-- -----------------------------------------------------------------------------
CREATE TABLE products (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    brand TEXT NOT NULL DEFAULT '',
    category VARCHAR(20) NOT NULL,
    variety TEXT NOT NULL DEFAULT '',
    abv NUMERIC(5,2),
    price_usd NUMERIC(12,2),
    rating NUMERIC(8,3),
    rating_scale_max NUMERIC(8,3),
    country TEXT NOT NULL DEFAULT '',
    region TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    attributes JSONB NOT NULL DEFAULT '{}',
    source TEXT NOT NULL,
    search_text TEXT NOT NULL DEFAULT '',
    doc_tokens TEXT[] NOT NULL DEFAULT '{}',
    search_tokens TEXT[] NOT NULL DEFAULT '{}',
    search_doc TSVECTOR NOT NULL DEFAULT '',
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    name_orig TEXT,
    style_orig TEXT NOT NULL DEFAULT '',
    vintage SMALLINT,
    wine_key TEXT,
    abv_estimated BOOLEAN NOT NULL DEFAULT FALSE,
    image_url TEXT,
    image_source TEXT,
    CONSTRAINT ck_products_required CHECK (btrim(id) <> '' AND btrim(name) <> '' AND btrim(source) <> ''),
    CONSTRAINT ck_products_category CHECK (category IN ('위스키','와인','맥주','사케')),
    CONSTRAINT ck_products_abv CHECK (abv IS NULL OR abv BETWEEN 0 AND 100),
    CONSTRAINT ck_products_price CHECK (price_usd IS NULL OR (price_usd >= 0 AND price_usd < 'Infinity'::numeric)),
    CONSTRAINT ck_products_rating CHECK (
        (rating IS NULL) = (rating_scale_max IS NULL) AND
        (rating IS NULL OR (rating >= 0 AND rating_scale_max > 0 AND rating_scale_max < 'Infinity'::numeric AND rating <= rating_scale_max))
    ),
    CONSTRAINT ck_products_attributes CHECK (jsonb_typeof(attributes) = 'object'),
    CONSTRAINT ck_products_tokens CHECK (array_position(doc_tokens, NULL) IS NULL AND array_position(search_tokens, NULL) IS NULL),
    CONSTRAINT ck_products_vintage CHECK (vintage IS NULL OR vintage BETWEEN 1800 AND 2100)
);

CREATE FUNCTION catalog_search_document() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.search_doc := to_tsvector('simple', NEW.search_text);
    RETURN NEW;
END
$$;

CREATE TRIGGER products_search_document
    BEFORE INSERT OR UPDATE OF search_text ON products
    FOR EACH ROW EXECUTE FUNCTION catalog_search_document();

CREATE INDEX ix_products_search_doc ON products USING gin (search_doc);
CREATE INDEX ix_products_search_tokens ON products USING gin (search_tokens);
CREATE INDEX ix_products_category_id ON products (category, id) WHERE is_active;
CREATE INDEX ix_products_country_id ON products (country, id) WHERE is_active;
CREATE INDEX ix_products_country_name ON products (country, name, id) WHERE is_active;

CREATE TABLE product_sources (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    product_id TEXT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    source_name TEXT NOT NULL,
    source_key TEXT NOT NULL,
    source_url TEXT,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    content_hash VARCHAR(64) NOT NULL,
    confidence NUMERIC(5,4),
    review_status VARCHAR(16) NOT NULL DEFAULT 'unreviewed',
    attributes JSONB NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_product_sources_identity UNIQUE (source_name, source_key),
    CONSTRAINT ck_product_sources_required CHECK (btrim(source_name) <> '' AND btrim(source_key) <> ''),
    CONSTRAINT ck_product_sources_hash CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_product_sources_confidence CHECK (confidence IS NULL OR confidence BETWEEN 0 AND 1),
    CONSTRAINT ck_product_sources_status CHECK (review_status IN ('unreviewed','approved','rejected')),
    CONSTRAINT ck_product_sources_attributes CHECK (jsonb_typeof(attributes) = 'object')
);

CREATE INDEX ix_product_sources_product ON product_sources (product_id);
CREATE INDEX ix_product_sources_review ON product_sources (review_status, fetched_at DESC, id DESC);

CREATE MATERIALIZED VIEW product_term_stats AS
    SELECT ''::text AS token, 0::bigint AS document_frequency, count(*)::bigint AS corpus_size
    FROM products
    WHERE is_active
    UNION ALL
    SELECT term, count(*)::bigint, NULL::bigint
    FROM products
    CROSS JOIN LATERAL (SELECT DISTINCT unnest(doc_tokens) AS term) AS terms
    WHERE is_active AND term <> ''
    GROUP BY term;

CREATE UNIQUE INDEX ix_product_term_stats_token ON product_term_stats (token);

-- -----------------------------------------------------------------------------
-- 3. Reviews, External Reviews & Flavor Observations (Alembic 0003 + 0004 + 0005)
-- -----------------------------------------------------------------------------
CREATE TABLE external_reviews (
    id TEXT PRIMARY KEY,
    product_id TEXT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    source TEXT NOT NULL,
    text_type VARCHAR(16) NOT NULL,
    lang VARCHAR(8) NOT NULL DEFAULT 'en',
    body TEXT NOT NULL,
    source_url TEXT,
    source_rating NUMERIC(6,2),
    imported_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_external_reviews_required CHECK (btrim(id) <> '' AND btrim(source) <> '' AND btrim(body) <> ''),
    CONSTRAINT ck_external_reviews_text_type CHECK (text_type IN ('expert_review','user_review'))
);

CREATE INDEX ix_external_reviews_product ON external_reviews (product_id, text_type);

CREATE TABLE product_reviews (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    product_id TEXT NOT NULL REFERENCES products(id) ON DELETE RESTRICT,
    review_type VARCHAR(8) NOT NULL,
    body TEXT,
    content_version INTEGER NOT NULL DEFAULT 1,
    analysis_status VARCHAR(16) NOT NULL,
    analysis_attempts INTEGER NOT NULL DEFAULT 0,
    analysis_error_code TEXT,
    analysis_available_at TIMESTAMPTZ,
    analyzed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_product_reviews_user_product UNIQUE (user_id, product_id),
    CONSTRAINT uq_product_reviews_id_product UNIQUE (id, product_id),
    CONSTRAINT ck_product_reviews_type CHECK (review_type IN ('short','long')),
    CONSTRAINT ck_product_reviews_analysis_status CHECK (
        analysis_status IN ('not_required','pending','processing','succeeded','no_flavor','failed')
    ),
    CONSTRAINT ck_product_reviews_shape CHECK (
        (review_type = 'short' AND body IS NULL AND analysis_status = 'not_required') OR
        (review_type = 'long' AND body IS NOT NULL AND length(trim(body)) > 0 AND analysis_status <> 'not_required')
    ),
    CONSTRAINT ck_product_reviews_counters CHECK (content_version >= 1 AND analysis_attempts >= 0)
);

CREATE INDEX ix_product_reviews_product_created ON product_reviews (product_id, created_at DESC, id DESC);
CREATE INDEX ix_product_reviews_user_created ON product_reviews (user_id, created_at DESC, id DESC);
CREATE INDEX ix_product_reviews_analysis_queue ON product_reviews (analysis_available_at)
    WHERE analysis_status IN ('pending','processing','failed') AND analysis_available_at IS NOT NULL;

CREATE TABLE flavor_observations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    product_id TEXT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    source_type VARCHAR(20) NOT NULL,
    review_id UUID,
    source_key TEXT,
    sweet SMALLINT,
    acidity SMALLINT,
    umami SMALLINT,
    tannin SMALLINT,
    body SMALLINT,
    carbonation SMALLINT,
    alcohol SMALLINT,
    finish SMALLINT,
    fruity SMALLINT,
    floral_herbal SMALLINT,
    nutty_roasted SMALLINT,
    oak_vanilla SMALLINT,
    spicy SMALLINT,
    yeast_earthy SMALLINT,
    peat_smoky SMALLINT,
    review_content_version INTEGER,
    model_name TEXT,
    prompt_version TEXT,
    input_hash VARCHAR(64),
    evidence JSONB NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    external_review_id TEXT REFERENCES external_reviews(id) ON DELETE CASCADE,
    CONSTRAINT fk_flavor_observations_review FOREIGN KEY (review_id, product_id)
        REFERENCES product_reviews(id, product_id) ON DELETE CASCADE,
    CONSTRAINT uq_flavor_observations_review UNIQUE (review_id),
    CONSTRAINT uq_flavor_observations_external_review UNIQUE (external_review_id),
    CONSTRAINT ck_flavor_observations_source CHECK (
        source_type IN ('short_review','long_review_llm','product_ai','external_review')
    ),
    CONSTRAINT ck_flavor_observations_owner CHECK (
        (source_type IN ('short_review','long_review_llm')) = (review_id IS NOT NULL) AND
        (source_type = 'product_ai') = (source_key IS NOT NULL)
    ),
    CONSTRAINT ck_flavor_observations_external CHECK (
        (source_type <> 'external_review' OR external_review_id IS NOT NULL) AND
        (external_review_id IS NULL OR source_type IN ('external_review','product_ai'))
    ),
    CONSTRAINT ck_flavor_observations_provenance CHECK (
        source_type = 'short_review' OR (model_name IS NOT NULL AND prompt_version IS NOT NULL)
    ),
    CONSTRAINT ck_flavor_observations_review_version CHECK (
        (source_type = 'long_review_llm') = (review_content_version IS NOT NULL)
    ),
    CONSTRAINT ck_flavor_observations_evidence CHECK (jsonb_typeof(evidence) = 'object'),
    CONSTRAINT ck_flavor_observations_sweet CHECK (sweet IS NULL OR sweet BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_acidity CHECK (acidity IS NULL OR acidity BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_umami CHECK (umami IS NULL OR umami BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_tannin CHECK (tannin IS NULL OR tannin BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_body CHECK (body IS NULL OR body BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_carbonation CHECK (carbonation IS NULL OR carbonation BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_alcohol CHECK (alcohol IS NULL OR alcohol BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_finish CHECK (finish IS NULL OR finish BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_fruity CHECK (fruity IS NULL OR fruity BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_floral_herbal CHECK (floral_herbal IS NULL OR floral_herbal BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_nutty_roasted CHECK (nutty_roasted IS NULL OR nutty_roasted BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_oak_vanilla CHECK (oak_vanilla IS NULL OR oak_vanilla BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_spicy CHECK (spicy IS NULL OR spicy BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_yeast_earthy CHECK (yeast_earthy IS NULL OR yeast_earthy BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_peat_smoky CHECK (peat_smoky IS NULL OR peat_smoky BETWEEN 0 AND 10),
    CONSTRAINT ck_flavor_observations_any_score CHECK (
        num_nonnulls(
            sweet, acidity, umami, tannin, body,
            carbonation, alcohol, finish, fruity, floral_herbal,
            nutty_roasted, oak_vanilla, spicy, yeast_earthy, peat_smoky
        ) >= 1
    )
);

CREATE INDEX ix_flavor_observations_product ON flavor_observations (product_id, source_type);
CREATE UNIQUE INDEX uq_flavor_observations_product_ai ON flavor_observations (product_id, source_key)
    WHERE source_type = 'product_ai';

-- -----------------------------------------------------------------------------
-- 4. Personal Records: Collection & Scan History (Alembic 0006_personal_records)
-- -----------------------------------------------------------------------------
CREATE TABLE user_products (
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    product_id TEXT NOT NULL REFERENCES products(id) ON DELETE RESTRICT,
    is_favorite BOOLEAN NOT NULL DEFAULT FALSE,
    tasted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_user_products PRIMARY KEY (user_id, product_id),
    CONSTRAINT ck_user_products_state CHECK (is_favorite OR tasted_at IS NOT NULL)
);

CREATE INDEX ix_user_products_user_updated ON user_products (user_id, updated_at DESC, product_id);
CREATE INDEX ix_user_products_user_tasted ON user_products (user_id, tasted_at DESC, product_id)
    WHERE tasted_at IS NOT NULL;
CREATE INDEX ix_user_products_product ON user_products (product_id);

CREATE TABLE scan_histories (
    id UUID NOT NULL,
    user_id VARCHAR(36) NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    matched_product_id TEXT REFERENCES products(id) ON DELETE RESTRICT,
    result_status VARCHAR(20) NOT NULL,
    extraction JSONB NOT NULL DEFAULT '{}'::jsonb,
    candidates JSONB NOT NULL DEFAULT '[]'::jsonb,
    match_score NUMERIC(12,6),
    extraction_confidence NUMERIC(5,4),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_scan_histories PRIMARY KEY (id),
    CONSTRAINT ck_scan_histories_status CHECK (
        result_status IN ('HIT','AMBIGUOUS','LOW_CONFIDENCE','ENRICHED','MISS')
    ),
    CONSTRAINT ck_scan_histories_extraction CHECK (jsonb_typeof(extraction) = 'object'),
    CONSTRAINT ck_scan_histories_candidates CHECK (
        jsonb_typeof(candidates) = 'array' AND jsonb_array_length(candidates) <= 10
    ),
    CONSTRAINT ck_scan_histories_score CHECK (
        match_score IS NULL OR (match_score >= 0 AND match_score < 1000000)
    ),
    CONSTRAINT ck_scan_histories_confidence CHECK (
        extraction_confidence IS NULL OR extraction_confidence BETWEEN 0 AND 1
    )
);

CREATE INDEX ix_scan_histories_user_created ON scan_histories (user_id, created_at DESC, id DESC);
CREATE INDEX ix_scan_histories_product ON scan_histories (matched_product_id);
