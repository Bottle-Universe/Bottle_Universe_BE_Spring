-- =============================================================================
-- V11__product_display_name_indexes.sql
-- V10에서 추가한 이름의 제약을 검증하고 인덱스를 만든다. 상품 전체를 읽지만 그동안에도 상품을 조회할 수 있다.
-- =============================================================================

ALTER TABLE products VALIDATE CONSTRAINT ck_products_display_names;

-- 이름을 붙인 상품만 담는 작은 인덱스. 나머지 상품은 기존 `ix_products_dogam_iso_name`을 그대로 쓴다.
CREATE INDEX ix_products_dogam_iso_name_ko
    ON products (country_iso, name_ko, id)
    WHERE is_active = true AND name_ko IS NOT NULL;

CREATE INDEX ix_products_dogam_iso_name_en
    ON products (country_iso, name_en, id)
    WHERE is_active = true AND name_en IS NOT NULL;

CREATE INDEX ix_products_name_search_trgm
    ON products USING gin (name_search gin_trgm_ops)
    WHERE is_active = true AND name_search IS NOT NULL;
